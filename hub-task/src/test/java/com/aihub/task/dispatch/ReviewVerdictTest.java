package com.aihub.task.dispatch;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复核结论的解析与"跳过原因"。
 *
 * <p>这组用例守的是一件事：<b>复核的结论必须真的能改变任务终态，而且只有明确否决才算数</b>。
 * 修之前复核结论只是一段自由文本，被拼进执行报告就完事 —— 复核跑不跑、说好说坏，
 * 任务都是 SUCCESS，那它就是个装饰。
 */
class ReviewVerdictTest {

    private static HubTask task(String complexity) {
        HubTask t = new HubTask();
        t.setTaskNo("TASK-TEST");
        t.setTitle("修一个空指针");
        t.setRawRequirement("PmsServerApplication 启动时报空指针，请修掉");
        t.setTaskType(TaskType.CODE_CHANGE);
        t.setComplexity(complexity);
        return t;
    }

    private static TaskAgent participant(String role, Long agentId, String status) {
        TaskAgent ta = new TaskAgent();
        ta.setRole(role);
        ta.setAgentId(agentId);
        ta.setStatus(status);
        return ta;
    }

    // ---------------------------------------------------------------- 解析

    @Test
    @DisplayName("结论行写「可以接受」→ 通过")
    void explicitAcceptIsPass() {
        assertEquals(ReviewPlanner.Verdict.PASS,
                ReviewPlanner.parse("改动集中在 PmsServerApplication，逻辑没问题。\n结论：可以接受"));
    }

    @Test
    @DisplayName("结论行写「有问题」→ 否决")
    void explicitRejectIsReject() {
        assertEquals(ReviewPlanner.Verdict.REJECT,
                ReviewPlanner.parse("缺了空值判断。\n结论：有问题"));
    }

    @Test
    @DisplayName("「不可以接受」绝不能被读成「可以接受」—— 这是最危险的一种错")
    void negatedAcceptIsNotAccept() {
        // 「不可以接受」里含「可以接受」子串。若先判正面词，一句明确的否决
        // 会被读成通过，任务带着缺陷进 SUCCESS，而且日志上写的是"可接受"。
        assertEquals(ReviewPlanner.Verdict.REJECT,
                ReviewPlanner.parse("结论：不可以接受"));
        assertEquals(ReviewPlanner.Verdict.REJECT,
                ReviewPlanner.parse("结论：不能接受，需要回滚"));
        assertEquals(ReviewPlanner.Verdict.REJECT,
                ReviewPlanner.parse("结论：不建议合并"));
    }

    @Test
    @DisplayName("正文提到问题但结论行是通过 → 通过，不能全文匹配")
    void bodyMentioningProblemDoesNotVeto() {
        String output = """
                改动只有三个文件，边界条件都补了，测试覆盖了新增分支。
                有一处小瑕疵：变量名 currentbox 用的是 camelCase 而非项目惯用的 lowerCamelBack，
                不影响行为，建议后续统一。
                结论：可以接受""";
        assertEquals(ReviewPlanner.Verdict.PASS, ReviewPlanner.parse(output),
                "结论行明确说可以接受时，正文里出现过「问题」字样不该把任务否掉");
    }

    @Test
    @DisplayName("没有结论行、正文里提到问题 → 有疑虑，不阻塞")
    void problemWithoutConclusionIsConcern() {
        assertEquals(ReviewPlanner.Verdict.CONCERN,
                ReviewPlanner.parse("这里有问题：空指针没判。另外测试也没覆盖。"));
        assertFalse(ReviewPlanner.Verdict.CONCERN.blocking(),
                "有疑虑但不明确否决，不该改变任务终态 —— 否则复核会变成随机否决器");
    }

    @Test
    @DisplayName("空输出 / 只说客套话 → 未给出结论，不阻塞")
    void noConclusionAtAllIsNone() {
        assertEquals(ReviewPlanner.Verdict.NONE, ReviewPlanner.parse(null));
        assertEquals(ReviewPlanner.Verdict.NONE, ReviewPlanner.parse("   "));
        assertEquals(ReviewPlanner.Verdict.NONE, ReviewPlanner.parse("我看过了，改动挺干净的。"));
        assertFalse(ReviewPlanner.Verdict.NONE.blocking(),
                "复核没给出结论是我们这侧的问题，不该让用户的任务背锅");
    }

    @Test
    @DisplayName("多个结论行时取最后一个 —— 复核者常常先写草稿结论再修正")
    void lastConclusionWins() {
        String output = """
                先看 diff。
                结论：有问题
                等一下，我重新看了 WorkspaceGuard 那段，它确实兜住了空值。
                结论：可以接受""";
        assertEquals(ReviewPlanner.Verdict.PASS, ReviewPlanner.parse(output));
    }

    @Test
    @DisplayName("Markdown 加粗与中英冒号都能认")
    void conclusionLineFormatIsLenient() {
        assertEquals(ReviewPlanner.Verdict.REJECT, ReviewPlanner.parse("**结论**：有问题"));
        assertEquals(ReviewPlanner.Verdict.PASS, ReviewPlanner.parse("结论: 可以接受"));
        assertEquals(ReviewPlanner.Verdict.PASS, ReviewPlanner.parse("## 结论：可以接受"));
    }

    @Test
    @DisplayName("「结论：」出现在句中被当成结论行会误判，所以只认行首")
    void conclusionWordInMiddleIsNotConclusion() {
        // 这一句本来就该判 CONCERN（有疑虑），不该因为句中有"结论："就变成 PASS
        assertEquals(ReviewPlanner.Verdict.CONCERN,
                ReviewPlanner.parse("我还有一个结论：可以接受，但过程有问题。"));
    }

    @Test
    @DisplayName("只有 REJECT 会挡任务")
    void onlyRejectBlocks() {
        assertTrue(ReviewPlanner.Verdict.REJECT.blocking());
        for (ReviewPlanner.Verdict v : List.of(ReviewPlanner.Verdict.PASS,
                ReviewPlanner.Verdict.CONCERN, ReviewPlanner.Verdict.NONE)) {
            assertFalse(v.blocking(), v + " 不该挡任务");
        }
    }

    @Test
    @DisplayName("每一档都有中文标签，报告里要能直接印出来")
    void everyVerdictHasLabel() {
        for (ReviewPlanner.Verdict v : ReviewPlanner.Verdict.values()) {
            assertNotNull(v.label());
            assertFalse(v.label().isBlank());
        }
        assertEquals("有问题", ReviewPlanner.Verdict.REJECT.label());
        assertEquals("可接受", ReviewPlanner.Verdict.PASS.label());
    }

    // ---------------------------------------------------------------- 提示词

    @Test
    @DisplayName("下发的提示词必须把结论格式写死，否则模型怎么写都收不到判定")
    void promptDemandsMachineReadableConclusion() {
        var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "SUCCESS");
        assertNotNull(plan);
        assertTrue(plan.prompt().contains("结论：可以接受"), "要给出可直接照抄的样板");
        assertTrue(plan.prompt().contains("结论：有问题"));
        assertTrue(plan.prompt().contains("最后一行"), "要说明必须放在最后一行，不然会被后面的正文冲掉");
    }

    // ---------------------------------------------------------------- 跳过原因

    @Test
    @DisplayName("单候选 Agent 导致没复核者时，必须说明为什么 —— 不能静默跳过")
    void skipDueToMissingReviewerIsExplained() {
        String why = ReviewPlanner.explainSkip(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE)));
        assertNotNull(why, "TASK-10106 就是这种：MEDIUM 任务、成功、却一条复核记录都没有");
        assertTrue(why.contains("只有一个候选 Agent"));
    }

    @Test
    @DisplayName("简单任务不复核是设计如此，不值得每次写一行日志")
    void skipForSimpleTaskIsSilent() {
        assertNull(ReviewPlanner.explainSkip(task(TaskType.SIMPLE),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE))));
    }

    @Test
    @DisplayName("复核者已经跑过时给出的是另一句话 —— 和「没派成功」不能混为一谈")
    void skipBecauseAlreadyRanSaysSo() {
        String why = ReviewPlanner.explainSkip(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                        participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_DONE)));
        assertNotNull(why);
        assertTrue(why.contains("已经执行过"), "实际是: " + why);
    }

    @Test
    @DisplayName("能派复核时不需要解释")
    void noExplanationWhenReviewWillRun() {
        assertNull(ReviewPlanner.explainSkip(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                        participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED))));
    }

    @Test
    @DisplayName("null 入参不炸")
    void explainSkipHandlesNull() {
        assertNull(ReviewPlanner.explainSkip(null, List.of()));
        assertNotNull(ReviewPlanner.explainSkip(task(TaskType.MEDIUM), null));
    }
}
