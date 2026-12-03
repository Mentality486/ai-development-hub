package com.aihub.task.dispatch;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskType;

import java.util.List;

/**
 * 决定"这次任务要不要复核、复核谁、让复核者看什么"。
 *
 * <p>抽成无依赖的静态类而不是写进 {@code TaskDispatcher}：那个方法要十来个依赖才能跑，
 * 测它等于测 mock 编排；而"该不该复核/给复核者看什么"恰恰是最容易写错、也最该被钉住的部分。
 *
 * <p>背景：复核者这条线此前只走了一半。{@code TaskService} 按得分挑了第二个 Agent 并写了
 * {@code hub_task_agent} 记录，但全仓 {@code ROLE_REVIEWER} 只有定义和赋值两处引用，
 * 执行路径从没读过它 —— 库里三条复核记录全停在 ASSIGNED，一次都没跑过。
 * 界面写着"复核者：Claude Code"，实际只有主 Agent 干完活。
 */
public final class ReviewPlanner {

    private ReviewPlanner() {
    }

    /** 复核计划：由谁复核、给它下发什么。 */
    public record Plan(Long agentId, String agentKeyHint, String prompt) {
    }

    /**
     * @param participants 该任务在 {@code hub_task_agent} 里的全部参与者
     * @param buildResult  编译验收结果（SUCCESS/FAILED/SKIPPED）
     * @param testResult   测试验收结果
     * @return 无需复核时返回 null
     */
    public static Plan plan(HubTask task, List<TaskAgent> participants,
                            String buildResult, String testResult) {
        if (task == null || participants == null) {
            return null;
        }
        // 简单任务不复核：需求里"简单任务选单个 Agent"就是明确不搞这一套，
        // 硬加一道复核只会把一次改动拖成两次调用。
        if (TaskType.SIMPLE.equals(task.getComplexity())) {
            return null;
        }
        TaskAgent reviewer = null;
        for (TaskAgent ta : participants) {
            if (ta == null || !TaskAgent.ROLE_REVIEWER.equals(ta.getRole())) {
                continue;
            }
            // 只挑还没跑过的。复核者若已被标成 DONE/FAILED/RUNNING，
            // 再派一次会让 agent_id 上出现两条互相矛盾的执行记录。
            if (!TaskAgent.STATUS_ASSIGNED.equals(ta.getStatus())) {
                continue;
            }
            reviewer = ta;
            break;
        }
        if (reviewer == null || reviewer.getAgentId() == null) {
            return null;
        }
        return new Plan(reviewer.getAgentId(), null,
                prompt(task, buildResult, testResult));
    }

    static String prompt(HubTask task, String buildResult, String testResult) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是这次任务的复核者。主执行 Agent 已经改完代码，当前目录就是任务的独立工作区。\n\n");
        sb.append("请独立检查这次改动：\n");
        sb.append("1. 用 git diff 看这次到底改了哪些文件、具体改了什么；\n");
        sb.append("2. 判断这些改动是否真的实现了下面的需求，有没有漏改、误改、引入新问题；\n");
        sb.append("3. 编译和单元测试已经由系统跑过（编译 ").append(text(buildResult))
                .append("，测试 ").append(text(testResult)).append("），你不用重跑，重点看逻辑。\n\n");
        sb.append("原始需求：\n").append(text(task.getRawRequirement())).append("\n");
        if (task.getTitle() != null && !task.getTitle().isBlank()) {
            sb.append("\n任务标题：").append(task.getTitle()).append("\n");
        }
        sb.append("\n最后用一段话给结论：可以接受，或者有问题（有问题就逐条列出具体位置和原因）。");
        return sb.toString();
    }

    private static String text(String s) {
        return s == null || s.isBlank() ? "（无）" : s.trim();
    }
}
