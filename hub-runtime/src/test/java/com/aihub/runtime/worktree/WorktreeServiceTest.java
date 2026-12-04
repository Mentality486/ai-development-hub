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

    // ---------------------------------------------------------------- 合并回默认分支

    /**
     * 快进合并把任务分支上的提交送进主副本。
     *
     * <p>这条用例对应修复前的死局：任务"成功"了，改动躺在 worktree 里，
     * 而 worktree 一被回收、分支一被删，成果就没了 —— 用户手里只剩一句
     * 「改动文件 3 个」。所以断言必须落在主副本的文件内容上，
     * 而不是只断言返回值说 merged=true。
     */
    @Test
    @DisplayName("快进合并：任务分支的改动真的落到主副本上")
    void mergesBackIntoDefaultBranch() throws Exception {
        Path own = newRepo("merge-ok");
        String branch = currentBranch(own);
        WorktreeService.WorktreeResult r = service.create(own.toString(), "TASK-M1", null, true);
        Path wt = Path.of(r.path());
        Files.writeString(wt.resolve("README.md"), "# changed by task\n", StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task change");

        WorktreeService.MergeResult m = service.mergeBack(own.toString(), "TASK-M1", branch);
        assertTrue(m.merged(), "应合并成功：" + m.message());
        assertEquals("# changed by task\n",
                Files.readString(own.resolve("README.md"), StandardCharsets.UTF_8),
                "主副本内容应已更新 —— 只报 merged=true 而文件没变等于没合");
        assertEquals("task/TASK-M1", m.from());
        assertEquals(branch, m.to());
        service.remove(own.toString(), "TASK-M1", true);
    }

    @Test
    @DisplayName("目标分支上有别人的新提交时不做合并提交，只回一句要人工处理")
    void refusesNonFastForwardMerge() throws Exception {
        Path own = newRepo("merge-ff");
        String branch = currentBranch(own);
        service.create(own.toString(), "TASK-M2", null, true);
        Path wt = tmpRoot.resolve("worktrees/TASK-M2");
        Files.writeString(wt.resolve("README.md"), "# task\n", StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task change");

        // 主分支在任务期间又往前走了一步 —— 这就是快进不了的典型现场
        Files.writeString(own.resolve("other.txt"), "new\n", StandardCharsets.UTF_8);
        git(own, "add", ".");
        git(own, "commit", "-q", "-m", "someone else");

        WorktreeService.MergeResult m = service.mergeBack(own.toString(), "TASK-M2", branch);
        assertFalse(m.merged(), "不该合进去");
        assertTrue(m.message().contains("人工处理"), "要讲清下一步怎么做：" + m.message());
        // 关键：主副本不能被弄成半合并状态
        assertEquals("new\n", Files.readString(own.resolve("other.txt"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(own.resolve("README.md.orig")));
        assertEquals("# demo\n", Files.readString(own.resolve("README.md"), StandardCharsets.UTF_8),
                "主副本不该有任何任务改动的痕迹");
        service.remove(own.toString(), "TASK-M2", true);
    }

    @Test
    @DisplayName("主副本不在目标分支上时拒绝，并指名要切到哪条分支")
    void refusesWhenMainCopyOnAnotherBranch() throws Exception {
        Path own = newRepo("merge-branch");
        String branch = currentBranch(own);
        // 任务分支得真实存在，否则会先撞上"分支不存在"那条校验，
        // 就验证不到"主副本在别的分支上"这个分支了。
        WorktreeService.WorktreeResult r = service.create(own.toString(), "TASK-M3", null, true);
        Path wt = Path.of(r.path());
        Files.writeString(wt.resolve("README.md"), "# task\n", StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task change");

        git(own, "checkout", "-q", "-b", "somewhere-else");
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.mergeBack(own.toString(), "TASK-M3", branch));
        assertTrue(e.getMessage().contains(branch), "提示里要带上目标分支名：" + e.getMessage());
        assertTrue(e.getMessage().contains("checkout"), e.getMessage());
        service.remove(own.toString(), "TASK-M3", true);
    }

    @Test
    @DisplayName("项目没填默认分支就拒绝，绝不替用户猜 master 还是 main")
    void refusesWhenTargetBranchMissing() throws Exception {
        Path own = newRepo("merge-notarget");
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.mergeBack(own.toString(), "TASK-M4", "  "));
        assertTrue(e.getMessage().contains("默认分支"), e.getMessage());
        assertTrue(e.getMessage().contains("项目管理"), "要指出去哪儿补：" + e.getMessage());
    }

    @Test
    @DisplayName("任务分支不存在时给出可读原因，而不是甩一段 git 报错")
    void reportsMissingTaskBranch() throws Exception {
        Path own = newRepo("merge-nobranch");
        String branch = currentBranch(own);
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.mergeBack(own.toString(), "TASK-M5", branch));
        assertTrue(e.getMessage().contains("task/TASK-M5"), e.getMessage());
        assertTrue(e.getMessage().contains("不存在"), e.getMessage());
    }

    @Test
    @DisplayName("主副本有不相关的未提交改动时照样能合并 —— 否则这台机器上永远合不了")
    void mergesEvenWhenUnrelatedFileIsDirty() throws Exception {
        Path own = newRepo("merge-dirty-ok");
        String branch = currentBranch(own);
        WorktreeService.WorktreeResult r = service.create(own.toString(), "TASK-M6", null, true);
        Path wt = Path.of(r.path());
        Files.writeString(wt.resolve("README.md"), "# changed by task\n", StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task change");

        // 主副本里另有一个文件没提交。原来的实现会因此整体拒绝合并。
        Files.writeString(own.resolve("notes.txt"), "my own work in progress\n", StandardCharsets.UTF_8);
        WorktreeService.MergeResult m = service.mergeBack(own.toString(), "TASK-M6", branch);

        assertTrue(m.merged(), "无关文件不干净不应挡住合并：" + m.message());
        assertEquals("# changed by task\n",
                Files.readString(own.resolve("README.md"), StandardCharsets.UTF_8));
        assertEquals("my own work in progress\n",
                Files.readString(own.resolve("notes.txt"), StandardCharsets.UTF_8),
                "用户没提交的改动必须原样留着，不能被合并卷走或覆盖");
        service.remove(own.toString(), "TASK-M6", true);
    }

    @Test
    @DisplayName("改动的正是要合并的那个文件时，交给 git 拒绝，并把原因翻成人话")
    void refusesWhenSameFileIsLocallyModified() throws Exception {
        Path own = newRepo("merge-dirty-same");
        String branch = currentBranch(own);
        WorktreeService.WorktreeResult r = service.create(own.toString(), "TASK-M7", null, true);
        Path wt = Path.of(r.path());
        Files.writeString(wt.resolve("README.md"), "# changed by task\n", StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task change");

        Files.writeString(own.resolve("README.md"), "# my uncommitted edit\n", StandardCharsets.UTF_8);
        WorktreeService.MergeResult m = service.mergeBack(own.toString(), "TASK-M7", branch);

        assertFalse(m.merged(), "同文件冲突必须拒绝：" + m.message());
        assertTrue(m.message().contains("没有被动过"), "要让人放心，说明没被弄乱：" + m.message());
        assertEquals("# my uncommitted edit\n",
                Files.readString(own.resolve("README.md"), StandardCharsets.UTF_8),
                "拒绝之后用户那份改动必须一字不差地留着");
        service.remove(own.toString(), "TASK-M7", true);
    }

    /** 每条合并用例自己开一个仓库：合并不像建/删 worktree 那样能干净回滚。 */
    private static Path newRepo(String name) throws Exception {
        Path p = tmpRoot.resolve(name);
        Files.createDirectories(p);
        Files.writeString(p.resolve("README.md"), "# demo\n", StandardCharsets.UTF_8);
        git(p, "init", "-q");
        git(p, "config", "user.email", "test@example.com");
        git(p, "config", "user.name", "Test");
        git(p, "add", ".");
        git(p, "commit", "-q", "-m", "init");
        return p;
    }

    /** git init 的默认分支名随系统配置变（master / main），用例里不能写死。 */
    private static String currentBranch(Path repo) throws Exception {
        Process p = new ProcessBuilder("git", "-C", repo.toString(), "rev-parse", "--abbrev-ref", "HEAD")
                .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("取当前分支失败：" + out);
        }
        return out;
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
