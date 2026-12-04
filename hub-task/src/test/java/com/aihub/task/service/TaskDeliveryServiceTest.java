package com.aihub.task.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.mapper.TaskDeliveryMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 交付物抓取的<b>真 git</b> 测试。
 *
 * <p>刻意不用桩件打桩 git 输出：这个类做的事全是「拼 git 命令、解析它的输出」，
 * 打桩等于把被测逻辑自己写一遍 —— 桩件说 diff 长什么样，代码就信什么，
 * 而真实 git 的格式（{@code --name-status} 的 A/M/D 前缀、{@code --numstat}
 * 用 tab 分隔、二进制文件写 "-"）才是唯一的事实来源。
 *
 * <p>代价是这些用例需要 git 和临时目录。两者在开发机与 CI 上都有。
 */
class TaskDeliveryServiceTest {

    @TempDir
    Path repo;

    /** 真正在 git 仓库之外的目录，用来测"这不是个仓库"的降级路径。 */
    @TempDir
    Path detached;

    /** 只记调用的假 mapper —— 这些用例验证的是"存到哪儿"，不是"数据库怎么存"。 */
    private TaskDeliveryMapper mapper;
    private final java.util.concurrent.atomic.AtomicReference<TaskDelivery> stored =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicInteger inserts =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger updates =
            new java.util.concurrent.atomic.AtomicInteger();

    private TaskDeliveryService service;

    @BeforeEach
    void setUp() throws Exception {
        mapper = org.mockito.Mockito.mock(TaskDeliveryMapper.class);
        org.mockito.Mockito.when(mapper.selectByTask(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i -> stored.get());
        org.mockito.Mockito.when(mapper.selectDiff(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i -> stored.get() == null ? null : stored.get().getDiffContent());
        org.mockito.Mockito.when(mapper.insert(org.mockito.ArgumentMatchers.any(TaskDelivery.class)))
                .thenAnswer(i -> {
                    inserts.incrementAndGet();
                    TaskDelivery d = i.getArgument(0);
                    d.setId(1L);
                    stored.set(d);
                    return 1;
                });
        org.mockito.Mockito.when(mapper.updateById(org.mockito.ArgumentMatchers.any(TaskDelivery.class)))
                .thenAnswer(i -> {
                    updates.incrementAndGet();
                    stored.set(i.getArgument(0));
                    return 1;
                });
        service = new TaskDeliveryService(mapper);
        git("init", "-q", "-b", "main");
        git("config", "user.email", "t@t");
        git("config", "user.name", "t");
        Files.writeString(repo.resolve("A.java"), "class A {}\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
    }

    @AfterEach
    void tearDown() {
        // 临时目录由 JUnit 清理，这里不用动
    }

    @Test
    void capturesNothingWhenWorkspaceIsClean() {
        TaskDeliveryService.Changes c = service.collect(repo);
        assertFalse(c.hasChanges(), "干净的工作区不该显示有改动");
        assertEquals(0, c.addedLines());
        assertEquals("改动文件 0 个", c.summaryText());
    }

    @Test
    void newFileShowsUpWithoutBeingCommitted() throws Exception {
        // 这条是回归用的：不先 git add，新文件（?? 状态）根本不会出现在
        // git diff 里，而 Agent 新建文件恰恰是最常见的产出。
        Files.writeString(repo.resolve("B.java"), "class B {}\n");
        TaskDeliveryService.Changes c = service.collect(repo);
        assertTrue(c.hasChanges(), "新建的文件必须出现在改动清单里");
        assertTrue(c.files().contains("B.java"), "清单里应该有 B.java，实际：" + c.files());
        assertTrue(c.diff().contains("+class B {}"), "diff 里应该有新增的那一行");
        assertEquals(1, c.addedLines());
        assertEquals(0, c.deletedLines());
    }

    @Test
    void modificationIsCountedAsBothAddAndDelete() throws Exception {
        Files.writeString(repo.resolve("A.java"), "class A { int x; }\n");
        TaskDeliveryService.Changes c = service.collect(repo);
        assertEquals(1, c.addedLines());
        assertEquals(1, c.deletedLines());
        assertTrue(c.summaryText().contains("+1/-1"), "统计要带增减行数，实际：" + c.summaryText());
    }

    @Test
    void collectDoesNotCommitAnything() throws Exception {
        Files.writeString(repo.resolve("C.java"), "class C {}\n");
        service.collect(repo);
        // collect 只是把改动纳入索引（git add），绝不能顺手提交：
        // 提交与否由项目配置决定，那是另一个方法的职责。
        String log = git("log", "--oneline");
        assertEquals(1, log.trim().split("\n").length, "collect 不该产生提交，实际 log：" + log);
    }

    @Test
    void commitCreatesOneCommitOnCurrentBranch() throws Exception {
        Files.writeString(repo.resolve("D.java"), "class D {}\n");
        TaskDeliveryService.Changes c = service.collect(repo);
        TaskDeliveryService.Commit commit = service.commitLocally(repo, "task TASK-1: 加个类");
        assertTrue(commit.committed(), "应当产生提交，实际：" + commit.message());
        assertEquals(40, commit.sha().length(), "sha 应是完整 40 位");
        String log = git("log", "--oneline");
        assertEquals(2, log.trim().split("\n").length);
        assertTrue(git("show", "--stat", "--oneline", "HEAD").contains("D.java"));
        // 提交后才有的 sha 应能对上 HEAD
        assertEquals(git("rev-parse", "HEAD").trim(), commit.sha());
        assertNotNull(c.diff());
    }

    @Test
    void commitWithNoChangesIsReportedNotFaked() {
        TaskDeliveryService.Commit commit = service.commitLocally(repo, "空提交");
        assertFalse(commit.committed(), "没有改动时不该产生提交");
        assertTrue(commit.message().contains("没有改动"), "要说清为什么没提交，实际：" + commit.message());
    }

    @Test
    void commitFailureReturnsReasonInsteadOfThrowing() throws Exception {
        // 制造一个必然失败的情形：索引里塞了冲突标记文件也拦不住 git，
        // 所以改用一个不存在的工作区目录 —— 这是真实会遇到的（worktree 已被删）。
        TaskDeliveryService.Commit commit =
                service.commitLocally(repo.resolve("not-exist"), "x");
        assertFalse(commit.committed());
        assertTrue(commit.message().contains("不存在"), "实际：" + commit.message());
    }

    @Test
    void collectOnNonRepoDegradesWithNote() throws Exception {
        // 必须用仓库**之外**的目录。早先写的是 repo.resolve("plain")，
        // 那还是这个 git 仓库的子目录，git add 照样成功、改动就是 0 个，
        // 于是这条用例实际测的是"空工作区"，靠 note 里那句统计文案才蒙混通过
        // （而 note 本该只放错误原因）。用独立临时目录才是真的非 git 工作区。
        TaskDeliveryService.Changes c = service.collect(detached);
        assertFalse(c.hasChanges());
        assertNotNull(c.note(), "拿不到改动必须留下原因，不能只说'没有改动'");
        assertFalse(c.note().isBlank());
    }

    @Test
    void successfulCollectLeavesNoteEmpty() throws Exception {
        // note 的语义是「抓不到时的原因」。抓到了还带着这句话，调度器就会拿它
        // 打一条「交付物抓取不完整」的假警报（实测 TASK-10121 的 897 号日志）。
        Files.writeString(repo.resolve("N.java"), "class N {}\n");
        TaskDeliveryService.Changes c = service.collect(repo);
        assertTrue(c.hasChanges());
        assertEquals("", c.note(), "抓到了就不该有错误原因，实际：" + c.note());
    }

    @Test
    void longDiffIsTruncatedAndFlagged() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < TaskDelivery.DIFF_MAX_CHARS; i++) {
            sb.append('x');
        }
        Files.writeString(repo.resolve("Big.txt"), sb.toString());
        TaskDeliveryService.Changes c = service.collect(repo);
        assertTrue(c.truncated(), "超长 diff 必须被标记为截断");
        assertTrue(c.diff().length() <= TaskDelivery.DIFF_MAX_CHARS + 200,
                "截断后不该还是原长度：" + c.diff().length());
        assertTrue(c.diff().contains("未保存"), "要说明后面没存");
    }

    @Test
    void fileListIsClippedWhenTooMany() throws Exception {
        for (int i = 0; i < 510; i++) {
            Files.writeString(repo.resolve("f" + i + ".txt"), "x\n");
        }
        TaskDeliveryService.Changes c = service.collect(repo);
        assertTrue(c.files().contains("还有"), "文件太多时要说还剩多少没列，实际尾部："
                + c.files().substring(Math.max(0, c.files().length() - 60)));
    }

    @Test
    void saveInsertsThenUpdatesSameRow() throws Exception {
        HubTask task = new HubTask();
        task.setId(7L);
        task.setTaskNo("TASK-7");
        Files.writeString(repo.resolve("E.java"), "class E {}\n");
        TaskDeliveryService.Changes c = service.collect(repo);
        TaskDeliveryService.Commit commit = service.commitLocally(repo, "第一次");

        TaskDelivery saved = service.save(task, c, commit);
        assertNotNull(saved.getCommitSha());

        // 重试：再改一次并再存，必须更新同一行而不是插第二行，
        // 否则详情页会看到两份 diff 混在一起。
        Files.writeString(repo.resolve("F.java"), "class F {}\n");
        TaskDeliveryService.Changes c2 = service.collect(repo);
        service.save(task, c2, service.commitLocally(repo, "第二次"));
        assertEquals(1, inserts.get(), "重试应覆盖而不是新增行");
        assertEquals(1, updates.get(), "第二次保存应当是一次更新，不是插入");
    }

    @Test
    void allowLocalCommitFallsBackToTrueWithoutConfigMapper() {
        // 没有项目配置读写能力时按"允许"处理，与 ProjectService.executionPolicy
        // 的默认值一致。不能因为读不到配置就悄悄变成"不提交"。
        assertTrue(service.allowLocalCommit(1L));
    }

    @Test
    void allowLocalCommitIsFalseWithoutProject() {
        // 没有项目的任务（例如通用工作区里跑的）不自动提交：
        // 提交到哪个仓库都说不清。
        assertFalse(service.allowLocalCommit(null));
    }

    @Test
    void allowMergeMainFallsBackToTrueSoDeliveryActuallyLands() {
        // 没有配置读写能力时按"允许"处理，与 ProjectService.executionPolicy 的默认值一致。
        // 这个默认值被改错过一次：最初是 false（那时候它管的是"放行 Agent 自己 merge"），
        // 换成"交付后由系统快进合并"之后仍然 false，结果每个任务都记 SKIPPED、
        // 改完的代码永远留在任务分支上被回收掉 —— 等于功能开箱不可用。
        assertTrue(service.allowMergeMain(1L),
                "默认关掉会让合并这一步永远走不到，改完的代码等于没改");
    }

    @Test
    void allowMergeMainIsFalseWithoutProject() {
        // 没有项目就没有默认分支，也就无从谈起"合并回哪里"。
        assertFalse(service.allowMergeMain(null));
    }

    // ------------------------------------------------------------ helpers

    private String git(String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "git 超时：" + String.join(" ", cmd));
        assertEquals(0, p.exitValue(), "git " + String.join(" ", cmd) + " 失败：" + out);
        return out;
    }
}
