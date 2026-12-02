package com.aihub.runtime.worktree;

import com.aihub.common.BusinessException;
import com.aihub.common.HubPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Git Worktree 的真实联调测试。
 *
 * <p>不用 mock：worktree 的价值全在"真的能隔离"，而 mock 一个 git 只能验证
 * 自己拼的命令行长什么样 —— 那种测试在 git 升级改行为时会一起骗人。
 *
 * <p>测试会真的建临时 git 仓库、真的开 worktree。若环境里没有 git，用例跳过。
 */
class WorktreeServiceTest {

    private static final WorktreeService service = new WorktreeService();

    private static Path tmpRoot;
    private static String originalHome;
    private static Path repo;

    @BeforeAll
    static void prepare() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(hasGit(), "环境里没有 git，跳过");

        tmpRoot = Files.createTempDirectory("aihub-wt-test");
        originalHome = System.getProperty(HubPaths.PROPERTY);
        System.setProperty(HubPaths.PROPERTY, tmpRoot.toString());

        // 造一个真实的最小 git 仓库（放在 worktrees 根之外，模拟"项目主副本"）
        repo = tmpRoot.resolve("project");
        Files.createDirectories(repo);
        Files.writeString(repo.resolve("README.md"), "# demo\n", StandardCharsets.UTF_8);
        git(repo, "init", "-q");
        git(repo, "config", "user.email", "test@example.com");
        git(repo, "config", "user.name", "Test");
        git(repo, "add", ".");
        git(repo, "commit", "-q", "-m", "init");

        Files.createDirectories(HubPaths.worktrees());
    }

    @AfterAll
    static void cleanup() throws IOException {
        if (originalHome == null) {
            System.clearProperty(HubPaths.PROPERTY);
        } else {
            System.setProperty(HubPaths.PROPERTY, originalHome);
        }
        if (tmpRoot != null && Files.exists(tmpRoot)) {
            try (Stream<Path> walk = Files.walk(tmpRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 清理失败不影响断言结论
                    }
                });
            }
        }
    }

    @Test
    @DisplayName("创建 worktree 后，改动只落在独立目录，主副本不受影响")
    void isolatesChangesFromMainCopy() throws Exception {
        WorktreeService.WorktreeResult r = service.create(repo.toString(), "TASK-1", null, true);
        Path wt = Path.of(r.path());
        assertEquals(tmpRoot.resolve("worktrees/TASK-1").toString(), wt.toString());
        assertEquals("task/TASK-1", r.branch());

        // 在 worktree 里改文件
        Files.writeString(wt.resolve("README.md"), "# changed in worktree\n", StandardCharsets.UTF_8);

        // 主副本必须原样不动 —— 这就是"互不干扰"的判据
        assertEquals("# demo\n", Files.readString(repo.resolve("README.md"), StandardCharsets.UTF_8));

        // 清理掉，避免影响后续用例（同一任务号不能重复创建）
        service.remove(repo.toString(), "TASK-1", true);
    }

    @Test
    @DisplayName("同一任务号重复创建会被拒绝，而不是静默复用旧目录")
    void rejectsDuplicateTaskNo() throws Exception {
        service.create(repo.toString(), "TASK-2", null, true);
        try {
            BusinessException e = assertThrows(BusinessException.class,
                    () -> service.create(repo.toString(), "TASK-2", null, true));
            // 提示里要给出实际路径，否则用户不知道去哪个目录清
            assertTrue(e.getMessage().contains("已存在"), e.getMessage());
        } finally {
            service.remove(repo.toString(), "TASK-2", true);
        }
    }

    @Test
    @DisplayName("非 git 目录拒绝创建 —— 不能把普通目录当仓库开 worktree")
    void rejectsNonGitDirectory() throws Exception {
        Path plain = tmpRoot.resolve("not-a-repo");
        Files.createDirectories(plain);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(plain.toString(), "TASK-3", null, true));
        assertTrue(e.getMessage().contains("不是 Git 仓库"), e.getMessage());
    }

    @Test
    @DisplayName("不存在的项目目录拒绝，并指出具体路径")
    void rejectsMissingDirectory() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create(tmpRoot.resolve("nope").toString(), "TASK-4", null, true));
        assertTrue(e.getMessage().contains("不存在"), e.getMessage());
    }

    @Test
    @DisplayName("有未提交改动时清理被拒绝，force 才删 —— 保护用户可能想留的改动")
    void refusesToRemoveDirtyWorktreeWithoutForce() throws Exception {
        service.create(repo.toString(), "TASK-5", null, true);
        Path wt = tmpRoot.resolve("worktrees/TASK-5");
        Files.writeString(wt.resolve("dirty.txt"), "uncommitted\n", StandardCharsets.UTF_8);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.remove(repo.toString(), "TASK-5", false));
        assertTrue(e.getMessage().contains("未提交"), e.getMessage());
        // 提示要讲清"确认不要了再强制清理"，而不是只报个错
        assertTrue(e.getMessage().contains("强制清理"), e.getMessage());

        // force 能删掉
        service.remove(repo.toString(), "TASK-5", true);
        assertFalse(Files.exists(wt), "force 后目录应已删除");
    }

    @Test
    @DisplayName("list 能看到主副本与新建的 worktree")
    void listsWorktrees() throws Exception {
        service.create(repo.toString(), "TASK-6", null, true);
        try {
            List<WorktreeService.WorktreeInfo> list = service.list(repo.toString());
            assertTrue(list.size() >= 2, "应至少有主副本 + 一个 worktree，实际：" + list);
            assertTrue(list.stream().anyMatch(w -> w.branch() != null && w.branch().equals("task/TASK-6")),
                    "列表里应包含 task/TASK-6，实际：" + list);
        } finally {
            service.remove(repo.toString(), "TASK-6", true);
        }
    }

    @Test
    @DisplayName("managed 只认托管根目录下的路径，别处一律 false")
    void managedOnlyUnderRoot() {
        assertTrue(service.managed(tmpRoot.resolve("worktrees/TASK-9").toString()));
        // 项目主副本不在 worktrees 下，不该被自动清理
        assertFalse(service.managed(repo.toString()));
        assertFalse(service.managed("/etc"));
        assertFalse(service.managed(null));
        // 同前缀的兄弟目录也不算
        assertFalse(service.managed(tmpRoot.resolve("worktrees-old/x").toString()));
    }

    @Test
    @DisplayName("任务号里的危险字符被清掉，不会穿越出工作区根目录")
    void sanitizesTaskNo() {
        // 关键是结果里不能留下 .. 造成的穿越
        String s = WorktreeService.sanitize("../../etc/passwd");
        assertFalse(s.contains(".."), "规范化后不能还带 ..：" + s);
        assertFalse(s.contains("/"), "不能带路径分隔符：" + s);
        // 正常任务号原样保留
        assertEquals("TASK-10001", WorktreeService.sanitize("TASK-10001"));
        // 空值拒绝
        assertThrows(BusinessException.class, () -> WorktreeService.sanitize(""));
        assertThrows(BusinessException.class, () -> WorktreeService.sanitize(null));
    }

    // ---------------------------------------------------------------- 工具

    private static boolean hasGit() {
        try {
            Process p = new ProcessBuilder("git", "--version").start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败: " + err);
        }
    }
}
