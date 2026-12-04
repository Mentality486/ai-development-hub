package com.aihub.task.service;

import com.aihub.common.MemoryScope;
import com.aihub.common.MemoryWriter;
import com.aihub.task.dispatch.ReviewPlanner;
import com.aihub.task.entity.HubTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 任务收尾时把"这次干了什么"写进记忆的另外四层。
 *
 * <p><b>为什么需要这个类</b>：{@code hub_memory} 支持五层记忆，读取路径（拼系统提示词时
 * {@code MemoryService.recall}）对系统、用户、项目、Agent 四层一直是有代码的，
 * 但修复前<b>只有用户层有写入方</b> —— 另外四层在库里恒为 0 条，读得到、没人写，
 * 等于从来没生效过。用户看到的症状是"它每次都不记得这个项目怎么构建、上次那个坑"。
 *
 * <p><b>为什么用固定标题覆盖写</b>：任务层的复盘如果每次任务追加一条，几百个任务之后
 * 就会把召回窗口（每层 8 条）占满，用户自己的偏好会被任务流水挤出去 —— 这正是
 * {@code MemoryWriterImpl.rememberAuto} 把重要度降到 3 想避免的问题。
 * 固定标题 + 按标题找到旧的那条改写，保证每层、每个归属键只有一条，内容永远是"最近一次"。
 *
 * <p><b>为什么所有写入都吞异常</b>：记忆是锦上添花。写不进去必须只留一条 warn，
 * 绝不能让一个真干成了活的任务因为"没记住"而变成失败。
 */
final class TaskMemoryRecorder {

    private static final Logger log = LoggerFactory.getLogger(TaskMemoryRecorder.class);

    private static final String TITLE_TASK = "任务复盘";
    private static final String TITLE_AGENT = "任务战绩";
    private static final String TITLE_PROJECT = "最近交付";
    private static final String TITLE_SYSTEM = "中枢运行概况";

    private static final int DETAIL_MAX = 400;

    private TaskMemoryRecorder() {
    }

    /**
     * 写任务层与 Agent 层（每次都有）。
     *
     * @param outcome {@code SUCCESS} 或 {@code FAILED}
     */
    static void recordTask(MemoryWriter writer, HubTask task, String outcome,
                           String detail, ReviewPlanner.Outcome review, String diffStat) {
        if (writer == null || task == null || task.getTaskNo() == null) {
            return;
        }
        String body = taskDigest(task, outcome, detail, review, diffStat);
        write(writer, MemoryScope.TASK, task.getTaskNo(), TITLE_TASK, body);
    }

    /** 写 Agent 层：这个 Agent 在这类活上的战绩，给下次调度参考。 */
    static void recordAgent(MemoryWriter writer, HubTask task, String agentKey,
                            String agentName, String outcome, String reason, String diffStat) {
        if (writer == null || agentKey == null || agentKey.isBlank()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(displayName(agentName, agentKey)).append("（").append(agentKey).append("）");
        if ("SUCCESS".equals(outcome)) {
            sb.append("完成过任务 ").append(task == null ? "" : task.getTaskNo());
            if (task != null && task.getComplexity() != null) {
                sb.append("（").append(task.getComplexity()).append("）");
            }
            sb.append("，编译与测试通过");
            if (diffStat != null && !diffStat.isBlank()) {
                sb.append("，").append(abbreviate(diffStat, 120));
            }
        } else {
            sb.append("在任务 ").append(task == null ? "" : task.getTaskNo()).append(" 上失败");
            if (reason != null && !reason.isBlank()) {
                sb.append("：").append(abbreviate(reason, 200));
            }
        }
        sb.append("。");
        write(writer, MemoryScope.AGENT, agentKey, TITLE_AGENT, sb.toString());
    }

    /** 写项目层：这个项目最近一次任务干了什么、交付了什么。 */
    static void recordProject(MemoryWriter writer, HubTask task, String projectName, String outcome,
                              String diffStat) {
        if (writer == null || task == null || task.getProjectId() == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (projectName != null && !projectName.isBlank()) {
            sb.append(projectName).append("：");
        }
        sb.append("最近一次任务 ").append(task.getTaskNo()).append(" ");
        sb.append("SUCCESS".equals(outcome) ? "已成功交付" : "失败了");
        if (task.getTitle() != null && !task.getTitle().isBlank()) {
            sb.append("（").append(abbreviate(task.getTitle(), 120)).append("）");
        }
        if (diffStat != null && !diffStat.isBlank()) {
            sb.append("，").append(abbreviate(diffStat, 160));
        }
        sb.append("。");
        write(writer, MemoryScope.PROJECT, String.valueOf(task.getProjectId()),
                TITLE_PROJECT, sb.toString());
    }

    /**
     * 写系统层：中枢自己的运行经验，全局一份。
     *
     * <p>这条不是"某个任务的细节"，而是"这个系统跑起来是什么样" ——
     * 比如最近一次失败是因为没有可调度的 Agent。它会进每一次系统提示词，
     * 所以内容是摘要而不是流水。
     */
    static void recordSystem(MemoryWriter writer, HubTask task, String outcome, String reason) {
        if (writer == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("最近一次任务收尾：").append(task == null ? "（无）" : task.getTaskNo())
                .append(" ").append("SUCCESS".equals(outcome) ? "成功" : "失败").append("。");
        if (!"SUCCESS".equals(outcome) && reason != null && !reason.isBlank()) {
            sb.append("原因：").append(abbreviate(reason, 200)).append("。");
        }
        write(writer, MemoryScope.SYSTEM, MemoryScope.GLOBAL_KEY, TITLE_SYSTEM, sb.toString());
    }

    private static void write(MemoryWriter writer, String scope, String scopeKey,
                              String title, String content) {
        try {
            String why = writer.rememberTitled(scope, scopeKey, title, content, null);
            if (why != null) {
                log.debug("写{}层记忆被跳过（{}）：{}", MemoryScope.label(scope), scopeKey, why);
            }
        } catch (RuntimeException e) {
            log.warn("写{}层记忆失败（{}）：{}", MemoryScope.label(scope), scopeKey, e.getMessage());
        }
    }

    private static String taskDigest(HubTask task, String outcome, String detail,
                                     ReviewPlanner.Outcome review, String diffStat) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户要的是「").append(abbreviate(nz(task.getRawRequirement(), task.getTitle()), 160))
                .append("」；").append("SUCCESS".equals(outcome) ? "已完成" : "未完成");
        if (task.getTaskType() != null) {
            sb.append("（类型 ").append(task.getTaskType()).append("）");
        }
        if (diffStat != null && !diffStat.isBlank()) {
            sb.append("，").append(abbreviate(diffStat, 160));
        }
        if (review != null && review.verdict() != null) {
            sb.append("；复核判定：").append(review.verdict().label());
        }
        if (detail != null && !detail.isBlank()) {
            sb.append("。").append(abbreviate(detail, DETAIL_MAX));
        }
        sb.append("。");
        return sb.toString();
    }

    private static String displayName(String agentName, String agentKey) {
        return agentName == null || agentName.isBlank() ? agentKey : agentName;
    }

    private static String nz(String s, String fallback) {
        return s == null || s.isBlank() ? (fallback == null ? "" : fallback) : s;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
