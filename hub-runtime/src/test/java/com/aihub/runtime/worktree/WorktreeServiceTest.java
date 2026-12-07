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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // ------------------------------------------------------------ 判干净

    /**
     * 这组用例盯的是回收器的新判据。
     *
     * <p>它决定"这个工作区能不能删"，说错一次的代价是不可逆的，所以不能只靠 mock：
     * {@code git status --porcelain} 对各种文件状态的反应必须实测 ——
     * 尤其是构建产物（被 gitignore 的 {@code target/}）到底算不算"有改动"，
     * 这件事靠猜会猜反。
     */

    @Test
    @DisplayName("干净的工作区判为可删 —— 构建产物不算改动")
    void cleanReturnsTrueForCleanWorktree() throws Exception {
        // .gitignore 必须在开 worktree 之前提交：worktree 是从 HEAD 检出来的，
        // 建完再往主副本加文件，worktree 里那版根本看不到它，
        // target/ 就成了"未跟踪文件"而不是"被忽略的构建产物"，用例会指向错误的结论。
        Path own = newRepo("clean-ok");
        Files.writeString(own.resolve(".gitignore"), "target/\n", StandardCharsets.UTF_8);
        git(own, "add", ".gitignore");
        git(own, "commit", "-q", "-m", "ignore target");

        WorktreeService.WorktreeResult r = service.create(own.toString(), "CLEAN-1", null, true);
        Path wt = Path.of(r.path());
        try {
            // 关键：造一堆构建产物。实测的现场里就有跑过 mvn package 与前端构建的
            // 工作区（416MB），如果把这些当"改动"，新判据等于没放宽。
            Files.createDirectories(wt.resolve("target"));
            Files.writeString(wt.resolve("target/app.jar"), "x".repeat(1000),
                    StandardCharsets.UTF_8);

            assertTrue(service.clean(wt.toString()),
                    "被 gitignore 的构建产物不算未提交改动，否则新判据等于没放宽");
        } finally {
            service.remove(own.toString(), "CLEAN-1", true);
        }
    }

    @Test
    @DisplayName("改过的文件判为不可删")
    void cleanReturnsFalseWhenFileModified() throws Exception {
        Path own = newRepo("clean-dirty");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "CLEAN-2", null, true);
        Path wt = Path.of(r.path());
        try {
            Files.writeString(wt.resolve("README.md"), "# changed\n", StandardCharsets.UTF_8);
            assertFalse(service.clean(wt.toString()),
                    "有未提交改动就是不可删 —— 那是这个任务唯一的一份成果");
        } finally {
            service.remove(own.toString(), "CLEAN-2", true);
        }
    }

    @Test
    @DisplayName("未跟踪的新文件也算不可删")
    void cleanReturnsFalseForUntrackedFile() throws Exception {
        Path own = newRepo("clean-untracked");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "CLEAN-3", null, true);
        Path wt = Path.of(r.path());
        try {
            Files.writeString(wt.resolve("New.java"), "class New {}\n", StandardCharsets.UTF_8);
            assertFalse(service.clean(wt.toString()),
                    "新文件不在 git 里，删掉就找不回来，必须算脏");
        } finally {
            service.remove(own.toString(), "CLEAN-3", true);
        }
    }

    @Test
    @DisplayName("目录已经不存在时判为可删 —— 没有东西可丢")
    void cleanOnMissingPathIsClean() throws Exception {
        Path own = newRepo("clean-missing");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "CLEAN-4", null, true);
        Path wt = Path.of(r.path());
        // 模拟"有人手工把目录删了"：实测有三个任务就是这么变成死链的，
        // 它们原来因为 git worktree remove 报 not a working tree 永远回收不掉。
        deleteRecursively(wt);
        assertTrue(service.clean(wt.toString()),
                "目录都没了，没有东西可丢，应当允许走收尾流程");
    }

    @Test
    @DisplayName("托管目录里但不是 git 工作区时，判不出来就按不可删处理")
    void cleanTreatsUnreadableDirectoryAsDirty() throws Exception {
        // 真实会遇到的形态：目录在托管根下，但里面的 .git 文件没了（被人手工删过、
        // 或者 cp 了一份出来）。这时 `git status` 返回 128，我们判不出"干不干净"。
        //
        // 判不出来必须按"不干净"处理：说"干净"的代价是删除，而删除不可逆。
        Path own = newRepo("clean-not-a-repo");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "CLEAN-5", null, true);
        Path wt = Path.of(r.path());
        Files.deleteIfExists(wt.resolve(".git"));

        assertFalse(service.clean(wt.toString()),
                "git 都读不出来，不能据此判断可以删");
    }

    @Test
    @DisplayName("托管范围之外的路径一律判为不可删")
    void cleanRefusesPathOutsideManagedRoot() {
        assertFalse(service.clean(repo.toString()),
                "不归我们管的路径不回答'干净' —— 这个答案会被用来决定要不要删");
        assertFalse(service.clean(null));
        assertFalse(service.clean("  "));
    }

    @Test
    @DisplayName("原因要说清是哪一种：不是仓库 ≠ 有改动")
    void dirtyReasonTellsWhichCaseItIs() throws Exception {
        // 现场撞到的原话是"任务 TASK-10114 的工作区里还有未提交的改动，不回收"，
        // 而那个目录（worktrees/tasks）根本不是 git 工作区，里面只有一个 README。
        // 人按这句话去找改动会一无所获，然后开始怀疑回收器本身。
        //
        // 诊断错比没有诊断更费时间 —— 所以每种 false 都要说清是哪一种。
        Path own = newRepo("reason-cases");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "REASON-1", null, true);
        Path wt = Path.of(r.path());
        try {
            String clean = service.dirtyReason(wt.toString());
            assertNull(clean, "刚建出来的工作区是干净的，不该有原因");

            Files.writeString(wt.resolve("README.md"), "# changed\n", StandardCharsets.UTF_8);
            String dirty = service.dirtyReason(wt.toString());
            assertNotNull(dirty);
            assertTrue(dirty.contains("没提交"), "有改动就要说有几个文件没提交，实际：" + dirty);

            // 换成"不是 git 仓库"的形态
            Files.deleteIfExists(wt.resolve(".git"));
            String notRepo = service.dirtyReason(wt.toString());
            assertNotNull(notRepo);
            assertTrue(notRepo.contains("不是 git 工作区"),
                    "这种要被说成'不是 git 工作区'，不能描成'有未提交的改动'，实际：" + notRepo);
            assertFalse(notRepo.contains("个文件没提交"),
                    "更不能顺带编出一个文件数，实际：" + notRepo);
        } finally {
            // .git 被删了，git worktree remove 也救不回来，直接清目录
            deleteRecursively(wt);
        }
    }

    @Test
    @DisplayName("托管范围外也要说清原因")
    void dirtyReasonExplainsOutOfScopePath() {
        String why = service.dirtyReason(repo.toString());
        assertNotNull(why);
        assertTrue(why.contains("托管"), "越界时要说是越界，实际：" + why);
    }

    @Test
    @DisplayName("目录已不存在时 remove 会清掉悬空登记而不是报错")
    void removeToleratesAlreadyPrunedWorktree() throws Exception {
        Path own = newRepo("prune-missing");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "PRUNE-1", null, true);
        Path wt = Path.of(r.path());
        deleteRecursively(wt);
        // 关键：目录删掉之后还要把登记也 prune 掉，才复现出线上那三个死链的形态。
        //
        // 只删目录是不够的 —— 实测 `git worktree remove` 对"登记还在、目录没了"
        // 自己就能成功（exit 0），所以那样写的用例测的是 git 自带的行为，
        // 根本碰不到我们这条恢复分支（第一版就是这样，把恢复分支删掉照样全绿）。
        //
        // 登记没了之后 `git worktree remove` 才会报
        // `fatal: '...' is not a working tree`，而线上正是这个错误让三个任务
        // 每小时失败一次、详情页永远显示一个不存在的路径。
        git(own, "worktree", "prune");

        service.remove(own.toString(), "PRUNE-1", false);

        Process list = new ProcessBuilder("git", "-C", own.toString(), "worktree", "list")
                .redirectErrorStream(true).start();
        String out = new String(list.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        list.waitFor(30, TimeUnit.SECONDS);
        assertFalse(out.contains("PRUNE-1"),
                "回收之后不应该还留着这条登记：" + out);
    }

    @Test
    @DisplayName("目录已不存在、但分支上有未合并提交时，remove 不许删分支")
    void removeKeepsBranchWhenMergedCheckFails() throws Exception {
        // TASK-10115 那条教训的另一半。当时是无条件 git branch -D 把成果删了，
        // 而现在这条路径连目录都不在了，更容易让人以为"什么都没有"而顺手删掉。
        Path own = newRepo("prune-keep-branch");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "PRUNE-2", null, true);
        Path wt = Path.of(r.path());
        Files.writeString(wt.resolve("README.md"), "# work in task branch\n",
                StandardCharsets.UTF_8);
        git(wt, "add", ".");
        git(wt, "commit", "-q", "-m", "task work");
        deleteRecursively(wt);
        git(own, "worktree", "prune");

        service.remove(own.toString(), "PRUNE-2", false);

        Process p = new ProcessBuilder("git", "-C", own.toString(), "branch", "--list",
                "task/PRUNE-2").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(30, TimeUnit.SECONDS);
        assertTrue(out.contains("task/PRUNE-2"),
                "分支里有没合进主副本的提交，删掉就等于把成果删了：" + out);
    }

    @Test
    @DisplayName("目录已不存在、分支内容也确实已合并时，remove 要顺手删掉分支")
    void removeDropsMergedBranchEvenWhenWorktreeIsGone() throws Exception {
        // 上一条的正面：两条路径（正常删目录 / 从 not a working tree 里恢复）
        // 走的是同一个 dropBranchIfMerged，规则必须一样。
        //
        // 缺这条用例时，把恢复分支里的 dropBranchIfMerged 删掉照样全绿 ——
        // 那意味着"已合并的分支"只能靠正常删目录那条路清理，而线上那三个死链
        // 永远走不到那条路，分支就会一条条积在那里（实测 mgiot-pms 里 13 条
        // task/* 分支有 9 条是这样留下的孤儿）。
        Path own = newRepo("prune-drop-branch");
        WorktreeService.WorktreeResult r = service.create(own.toString(), "PRUNE-3", null, true);
        Path wt = Path.of(r.path());
        // 不做任何提交 → 分支和主副本 HEAD 是同一个点，merge-base --is-ancestor 成立
        deleteRecursively(wt);
        git(own, "worktree", "prune");

        service.remove(own.toString(), "PRUNE-3", false);

        Process p = new ProcessBuilder("git", "-C", own.toString(), "branch", "--list",
                "task/PRUNE-3").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(30, TimeUnit.SECONDS);
        assertTrue(out.isEmpty(),
                "分支内容已经在主副本里了，留着只会越积越多：" + out);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 删不掉就留着，断言会说明问题
                }
            });
        }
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
