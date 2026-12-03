package com.aihub.task.dispatch;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReviewPlannerTest {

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

    @Test
    @DisplayName("简单任务不复核：需求里就是这样定的，硬加一道只会把一次改动拖成两次调用")
    void simpleTaskIsNotReviewed() {
        var plan = ReviewPlanner.plan(task(TaskType.SIMPLE),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                        participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "SUCCESS");
        assertNull(plan);
    }

    @Test
    @DisplayName("中等任务派复核者，且用的是派发阶段挑好的那个 Agent")
    void mediumTaskUsesAssignedReviewer() {
        var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                        participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "SUCCESS");
        assertNotNull(plan);
        assertEquals(2L, plan.agentId(), "复核者应当是派发时选定的那个，不能临时另挑");
    }

    @Test
    @DisplayName("复核者已经跑过就不再派：重复派会在同一 agent 上留两条矛盾的执行记录")
    void alreadyRanReviewerIsSkipped() {
        for (String done : List.of(TaskAgent.STATUS_DONE, TaskAgent.STATUS_FAILED,
                TaskAgent.STATUS_RUNNING)) {
            var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                    List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                            participant(TaskAgent.ROLE_REVIEWER, 2L, done)),
                    "SUCCESS", "SUCCESS");
            assertNull(plan, "复核者状态是 " + done + " 时不该再派一次");
        }
    }

    @Test
    @DisplayName("没挑复核者就返回 null，而不是拿主 Agent 顶替（自己复核自己没有意义）")
    void withoutReviewerNothingHappens() {
        var plan = ReviewPlanner.plan(task(TaskType.COMPLEX),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE)),
                "SUCCESS", "SUCCESS");
        assertNull(plan);
    }

    @Test
    @DisplayName("只有 ASSIST 记录时也不复核 —— 协助者不是复核者")
    void assistIsNotAReviewer() {
        var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_PRIMARY, 1L, TaskAgent.STATUS_DONE),
                        participant(TaskAgent.ROLE_ASSIST, 3L, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "SUCCESS");
        assertNull(plan);
    }

    @Test
    @DisplayName("复核者没有 agentId 时安全返回，不做半截动作")
    void reviewerWithoutAgentIdIsIgnored() {
        var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_REVIEWER, null, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "SUCCESS");
        assertNull(plan);
    }

    @Test
    @DisplayName("null 入参不炸：调度器可能拿到半初始化的任务")
    void nullInputsAreSafe() {
        assertNull(ReviewPlanner.plan(null, List.of(), "SUCCESS", "SUCCESS"));
        assertNull(ReviewPlanner.plan(task(TaskType.MEDIUM), null, "SUCCESS", "SUCCESS"));
    }

    @Test
    @DisplayName("下发给复核者的内容要带上原始需求，否则它只能猜这次该做什么")
    void promptCarriesOriginalRequirement() {
        var plan = ReviewPlanner.plan(task(TaskType.MEDIUM),
                List.of(participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED)),
                "SUCCESS", "FAILED");
        assertNotNull(plan);
        assertTrue(plan.prompt().contains("PmsServerApplication 启动时报空指针"),
                "复核提示里必须含原始需求原文");
        assertTrue(plan.prompt().contains("编译 SUCCESS"), "要把编译结果告诉它");
        assertTrue(plan.prompt().contains("测试 FAILED"), "要把测试结果告诉它");
        assertTrue(plan.prompt().contains("git diff"), "要明确让它自己看 diff，而不是听主 Agent 的转述");
        assertTrue(plan.prompt().contains("你不用重跑"), "已经跑过的别再让它跑一遍，白烧时间");
    }

    @Test
    @DisplayName("需求为空时也不能断句 —— 复核者收到半截提示会反过来问问题")
    void emptyRequirementStillProducesUsablePrompt() {
        HubTask t = task(TaskType.MEDIUM);
        t.setRawRequirement(null);
        var plan = ReviewPlanner.plan(t,
                List.of(participant(TaskAgent.ROLE_REVIEWER, 2L, TaskAgent.STATUS_ASSIGNED)),
                null, null);
        assertNotNull(plan);
        assertTrue(plan.prompt().contains("（无）"), "空需求要有个占位，不能让整句断掉");
    }
}
