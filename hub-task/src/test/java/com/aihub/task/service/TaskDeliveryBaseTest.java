package com.aihub.task.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aihub.task.mapper.TaskDeliveryMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 交付物必须相对<b>任务基线</b>计算，而不是只看工作区索引。
 *
 * <p>这里钉住一次端到端实测抓到的真事故（TASK-10120）：Agent 自己在任务工作区里
 * 提交了两次代码，于是 {@code git status} 干净、{@code git diff --cached} 为空，
 * 交付物被抓成「改动文件 0 个」「没有改动」「未创建本地提交」，而日志上半段明明
 * 还写着「改动统计：改动文件 3 个」。任务确实改了东西，报告里却是空的。
 *
 * <p>用真 git 而不是桩件：{@code merge-base}、{@code diff base..HEAD}、
 * {@code log base..HEAD} 这些行为只有真 git 说了算。
 */
class TaskDeliveryBaseTest {

    @TempDir
    Path repo;

    private TaskDeliveryService service;

    @BeforeEach
    void setUp() throws Exception {
        TaskDeliveryMapper mapper = org.mockito.Mockito.mock(TaskDeliveryMapper.class);
        service = new TaskDeliveryService(mapper);
        git("init", "-q", "-b", "main");
        git("config", "user.email", "t@t");
        git("config", "user.name", "t");
        Files.writeString(repo.resolve("A.java"), "class A {}\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
    }

    @Test
    @DisplayName("Agent 自己提交过：相对基线仍要算出改动，而不是报 0 个")
    void committedChangesStillCountedAgainstBase() throws Exception {
        // 真实的 worktree 是从默认分支切出来的任务分支，这里必须照着建模：
        // 直接在 main 上提交的话 merge-base 就等于 HEAD，差值为空 —— 那是测试写错了，
        // 不是代码错了。
        git("checkout", "-q", "-b", "task/t1");
        Files.writeString(repo.resolve("README.md"), "line\n");
        git("add", "-A");
        git("commit", "-q", "-m", "docs: 加一行");

        TaskDeliveryService.Changes c = service.collect(repo, "main");

        assertTrue(c.hasChanges(), "已提交的改动也是这个任务的成果，不能报 0 个");
        assertTrue(c.files().contains("README.md"), "清单里要有 README.md，实际：" + c.files());
        assertTrue(c.diff().contains("+line"), "diff 里要有那一行");
        assertEquals(1, c.addedLines());
    }

    @Test
    @DisplayName("相对基线要同时包含已提交和未提交的两部分")
    void workingTreeAndCommitsAreBothIncluded() throws Exception {
        git("checkout", "-q", "-b", "task/t1");
        Files.writeString(repo.resolve("committed.txt"), "a\n");
        git("add", "-A");
        git("commit", "-q", "-m", "已提交的");
        Files.writeString(repo.resolve("uncommitted.txt"), "b\n");

        TaskDeliveryService.Changes c = service.collect(repo, "main");

        assertTrue(c.files().contains("committed.txt"), "已提交的要在：" + c.files());
        assertTrue(c.files().contains("uncommitted.txt"), "未提交的也要在：" + c.files());
    }

    @Test
    @DisplayName("基线为空或解析不出来时退回只看索引，不去猜一个可能错的基线")
    void fallsBackToIndexWhenBaseIsUnusable() throws Exception {
        Files.writeString(repo.resolve("X.java"), "class X {}\n");

        TaskDeliveryService.Changes noBase = service.collect(repo, null);
        assertTrue(noBase.hasChanges(), "没有基线时仍要看得到未提交的改动");

        TaskDeliveryService.Changes bogus = service.collect(repo, "不存在的分支");
        assertTrue(bogus.hasChanges(), "基线解析失败时也要退回只看索引");
        assertTrue(bogus.files().contains("X.java"), "实际：" + bogus.files());
    }

    @Test
    @DisplayName("相对基线不会把基线之前的改动算进来")
    void changesOlderThanBaseAreNotCounted() throws Exception {
        // 先在 main 上有个老改动
        Files.writeString(repo.resolve("old.txt"), "old\n");
        git("add", "-A");
        git("commit", "-q", "-m", "老的");

        // 从这一刻起算基线
        String base = git("rev-parse", "HEAD").trim();

        Files.writeString(repo.resolve("new.txt"), "new\n");

        TaskDeliveryService.Changes c = service.collect(repo, base);

        assertTrue(c.files().contains("new.txt"), "新改动要在：" + c.files());
        assertFalse(c.files().contains("old.txt"),
                "基线之前的改动不该算到这个任务头上：" + c.files());
    }

    @Test
    @DisplayName("能列出 Agent 自己提交了哪几次")
    void listsCommitsMadeByAgent() throws Exception {
        git("checkout", "-q", "-b", "task/t1");
        Files.writeString(repo.resolve("a.txt"), "1\n");
        git("add", "-A");
        git("commit", "-q", "-m", "第一条");
        Files.writeString(repo.resolve("b.txt"), "2\n");
        git("add", "-A");
        git("commit", "-q", "-m", "第二条");

        List<String> commits = service.commitsSince(repo, "main");

        assertEquals(2, commits.size(), "应当认出两次提交：" + commits);
        assertTrue(commits.get(0).contains("第二条"), "最新的在前：" + commits);
    }

    @Test
    @DisplayName("没有基线时列不出提交，而不是列出全部历史")
    void noCommitsWithoutBase() throws Exception {
        assertTrue(service.commitsSince(repo, null).isEmpty());
        assertTrue(service.commitsSince(repo, "不存在的分支").isEmpty());
    }

    @Test
    @DisplayName("没提交过就没有提交可列")
    void noCommitsWhenNothingCommitted() {
        assertTrue(service.commitsSince(repo, "main").isEmpty());
    }

    @Test
    @DisplayName("headSha 认得出当前 HEAD")
    void headShaMatchesHead() throws Exception {
        String head = git("rev-parse", "HEAD").trim();
        assertEquals(head, service.headSha(repo));
    }

    // ------------------------------------------------------------ helpers

    private String git(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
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
