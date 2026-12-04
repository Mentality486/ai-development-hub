package com.aihub.task.service;

import com.aihub.common.MemoryScope;
import com.aihub.common.MemoryWriter;
import com.aihub.task.dispatch.ReviewPlanner;
import com.aihub.task.entity.HubTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 任务收尾时把结果写进记忆的另外四层（S10）。
 *
 * <p><b>修复前的症状</b>：{@code hub_memory} 里五层只有用户层有写入方，
 * 项目 / Agent / 任务 / 系统四层恒为 0 条 —— 而读取路径对这四层一直是有代码的。
 * 也就是说这四层"能读、没人写"，等于从来没生效过。
 *
 * <p>所以这里断言的不是"写成功了几次"，而是<b>每一层到底写了哪个 scope、哪个归属键、
 * 哪个标题</b>。写错层比不写更糟：一条本该属于某个任务的复盘如果落进用户层，
 * 会挤掉用户自己的偏好，而且换个人就看不出区别。
 */
class TaskMemoryRecorderTest {

    /** 记录所有写入请求的桩：只关心"哪一层、哪个键、什么标题"。 */
    private static final class RecordingWriter implements MemoryWriter {
        record Call(String scope, String scopeKey, String title, String content) {
        }

        final List<Call> calls = new ArrayList<>();
        RuntimeException boom;

        @Override
        public String remember(String userKey, String content, String source) {
            return "不该走这条路";
        }

        @Override
        public String rememberTitled(String scope, String scopeKey, String title, String content,
                                     String source) {
            if (boom != null) {
                throw boom;
            }
            calls.add(new Call(scope, scopeKey, title, content));
            return null;
        }
    }

    private static HubTask task() {
        HubTask t = new HubTask();
        t.setId(105L);
        t.setTaskNo("TASK-10115");
        t.setTitle("给 README 加一行");
        t.setRawRequirement("在 README.md 末尾加一行：S8 验证标记");
        t.setTaskType("CODE_CHANGE");
        t.setComplexity("MEDIUM");
        t.setProjectId(1L);
        return t;
    }

    private static RecordingWriter writer() {
        return new RecordingWriter();
    }

    @Test
    @DisplayName("成功收尾：四层各写一条，scope 与归属键都对")
    void successWritesFourLayers() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "SUCCESS", "编译 SUCCESS、测试 SUCCESS",
                new ReviewPlanner.Outcome("整体没问题", ReviewPlanner.Verdict.PASS), "改动文件 3 个（+4/-5）");
        TaskMemoryRecorder.recordAgent(w, task(), "claude-code", "Claude Code", "SUCCESS",
                "编译 SUCCESS", "改动文件 3 个（+4/-5）");
        TaskMemoryRecorder.recordProject(w, task(), "明景 PMS", "SUCCESS", "改动文件 3 个（+4/-5）");
        TaskMemoryRecorder.recordSystem(w, task(), "SUCCESS", null);

        assertThat(w.calls).hasSize(4);
        assertThat(w.calls).extracting(RecordingWriter.Call::scope).containsExactly(
                MemoryScope.TASK, MemoryScope.AGENT, MemoryScope.PROJECT, MemoryScope.SYSTEM);
        assertThat(w.calls.get(0).scopeKey()).isEqualTo("TASK-10115");
        assertThat(w.calls.get(1).scopeKey()).isEqualTo("claude-code");
        assertThat(w.calls.get(2).scopeKey()).isEqualTo("1");
        // 系统层只有一份，必须是 global —— 否则 MemoryService.validate 会拒掉
        assertThat(w.calls.get(3).scopeKey()).isEqualTo(MemoryScope.GLOBAL_KEY);
    }

    @Test
    @DisplayName("四种摘要各用固定标题，重复收尾不会越写越多")
    void titlesAreFixed() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "SUCCESS", null, null, null);
        TaskMemoryRecorder.recordAgent(w, task(), "codex", "Codex", "SUCCESS", null, null);
        TaskMemoryRecorder.recordProject(w, task(), "明景 PMS", "SUCCESS", null);
        TaskMemoryRecorder.recordSystem(w, task(), "SUCCESS", null);

        // 标题固定 = 同一个键永远命中同一条，覆盖写而不是追加；
        // 不固定的话几百个任务之后会把每层 8 条的召回窗口占满。
        assertThat(w.calls).extracting(RecordingWriter.Call::title)
                .containsExactly("任务复盘", "任务战绩", "最近交付", "中枢运行概况");
    }

    @Test
    @DisplayName("任务层摘要带上原始需求、结果、改动量与复核判定")
    void taskDigestCarriesTheFacts() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "SUCCESS", null,
                new ReviewPlanner.Outcome("看着可以", ReviewPlanner.Verdict.PASS),
                "改动文件 3 个（+4/-5）");

        String body = w.calls.get(0).content();
        assertThat(body).contains("TASK-10115".substring(0, 0) + "README.md 末尾加一行");
        assertThat(body).contains("已完成");
        assertThat(body).contains("改动文件 3 个");
        assertThat(body).contains("可接受");
    }

    @Test
    @DisplayName("失败收尾：说清是失败的，并带上原因")
    void failureIsRecordedAsFailure() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "FAILED", "步骤 2 执行失败：编译不过", null, null);
        TaskMemoryRecorder.recordSystem(w, task(), "FAILED", "步骤 2 执行失败：编译不过");

        assertThat(w.calls.get(0).content()).contains("未完成").contains("编译不过");
        assertThat(w.calls.get(1).content()).contains("失败").contains("编译不过");
    }

    @Test
    @DisplayName("没有项目 id 时跳过项目层，不写一条归属键为空的项目记忆")
    void projectLayerSkippedWithoutProjectId() {
        RecordingWriter w = writer();
        HubTask t = task();
        t.setProjectId(null);

        TaskMemoryRecorder.recordProject(w, t, null, "SUCCESS", "改动 1 个文件");

        // 归属键为空的项目记忆会被 selectGeneric(PROJECT) 当成"所有项目都适用"
        assertThat(w.calls).isEmpty();
    }

    @Test
    @DisplayName("没有 agentKey 时跳过 Agent 层")
    void agentLayerSkippedWithoutKey() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordAgent(w, task(), "  ", "某 Agent", "SUCCESS", null, null);
        assertThat(w.calls).isEmpty();
    }

    @Test
    @DisplayName("写记忆抛异常不能冒出来 —— 任务成败已由编译测试判定")
    void writeFailureNeverPropagates() {
        RecordingWriter w = writer();
        w.boom = new RuntimeException("数据库炸了");

        assertThatCode(() -> TaskMemoryRecorder.recordTask(w, task(), "SUCCESS", null, null, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskMemoryRecorder.recordSystem(w, task(), "FAILED", "x"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("writer 为 null 时静默返回，不抛 NPE")
    void nullWriterIsSafe() {
        assertThatCode(() -> TaskMemoryRecorder.recordTask(null, task(), "SUCCESS", null, null, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskMemoryRecorder.recordAgent(null, task(), "k", "n", "SUCCESS", null, null))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskMemoryRecorder.recordProject(null, task(), "p", "SUCCESS", null))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskMemoryRecorder.recordSystem(null, task(), "SUCCESS", null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("任务为空时静默返回，不抛 NPE")
    void nullTaskIsSafe() {
        RecordingWriter w = writer();
        assertThatCode(() -> TaskMemoryRecorder.recordTask(w, null, "SUCCESS", null, null, null))
                .doesNotThrowAnyException();
        // recordAgent 没有任务也要能写：Agent 战绩不依赖任务对象
        assertThatCode(() -> TaskMemoryRecorder.recordAgent(w, null, "codex", "Codex", "FAILED", "超时", null))
                .doesNotThrowAnyException();
        assertThat(w.calls).hasSize(1);
    }

    @Test
    @DisplayName("正文里的换行压成一行，避免标题为 key 的记忆内容散成多段")
    void contentIsSingleLine() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "FAILED",
                "步骤 1 失败\n第二行\t带缩进", null, null);

        assertThat(w.calls.get(0).content()).doesNotContain("\n").doesNotContain("\t");
    }

    @Test
    @DisplayName("超长原因被截断，不会把一条记忆撑成几千字")
    void longReasonIsTruncated() {
        RecordingWriter w = writer();
        TaskMemoryRecorder.recordTask(w, task(), "FAILED", "很长的原因".repeat(500), null, null);

        assertThat(w.calls.get(0).content().length()).isLessThan(1200);
    }
}
