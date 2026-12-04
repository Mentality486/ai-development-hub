package com.aihub.task.dispatch;

import com.aihub.task.entity.TaskType;

import java.util.ArrayList;
import java.util.List;

/**
 * 任务拆解器。
 *
 * <p>复杂任务拆成带依赖的步骤；简单任务不拆（拆了只会让一次执行变成三次，更慢也更贵）。
 *
 * <p>为什么拆解规则是硬的而不是让模型自由发挥：步骤直接决定"要有几个 Agent 会话、
 * 依赖怎么排序、失败怎么退"，让 LLM 随意产出步骤数会让调度器无从校验。
 * 第一阶段固定三种模板，每种都能说清依据；等有了真实任务样本再谈动态规划。
 */
public final class TaskPlanner {

    private TaskPlanner() {
    }

    /**
     * 一个计划步骤。
     *
     * @param seq         序号，从 1 开始
     * @param title       简短标题
     * @param description 给 Agent 的具体指令
     * @param dependsOn   依赖的前置 seq（逗号分隔），空表示可立即执行
     */
    public record PlannedStep(int seq, String title, String description, String dependsOn) {
    }

    /**
     * 按复杂度生成计划。
     *
     * <ul>
     *   <li>SIMPLE：一步做完，不拆
     *   <li>MEDIUM：先做，再自检（编译/测试），第二步依赖第一步
     *   <li>COMPLEX：分析 → 实施 → 验证，串行依赖
     * </ul>
     *
     * <p>三种模板之外，如果需求里出现"并且/然后"这类并列动作，追加一条独立的实施步骤，
     * 但它不依赖第一步（可以并行），这是唯一的地方式拆解——因为并列需求本来就是并行的。
     */
    public static List<PlannedStep> plan(String taskType, String complexity, String requirement) {
        String req = requirement == null ? "" : requirement.trim();
        List<PlannedStep> steps = new ArrayList<>();

        if (TaskType.SIMPLE.equals(complexity)) {
            steps.add(new PlannedStep(1, TaskType.label(taskType), buildPrompt(taskType, req, null), null));
            return steps;
        }

        if (TaskType.MEDIUM.equals(complexity)) {
            steps.add(new PlannedStep(1, TaskType.label(taskType) + "（实施）",
                    buildPrompt(taskType, req, null), null));
            steps.add(new PlannedStep(2, "自检：编译与测试",
                    "确认上一步的改动可以通过编译与现有测试。如果项目有构建命令请按项目配置执行；"
                            + "若发现编译或测试失败，请修复后再次确认。\n" + CONSTRAINTS,
                    "1"));
            return steps;
        }

        // COMPLEX
        steps.add(new PlannedStep(1, "分析现状",
                "先阅读相关代码并说明现状：涉及哪些文件、当前实现是什么、改动会影响什么。"
                        + "只做分析，不要修改任何文件。\n\n需求：" + req,
                null));
        steps.add(new PlannedStep(2, TaskType.label(taskType) + "（实施）",
                buildPrompt(taskType, req, "上一步的分析结论"), "1"));
        steps.add(new PlannedStep(3, "验证",
                "验证第 2 步的改动：编译、运行相关测试，并汇总结论。若失败请修复，不要跳过。\n" + CONSTRAINTS,
                "2"));
        return steps;
    }

    /**
     * 固定约束，拼进每一个"会改文件"的步骤里。
     *
     * <p>它们对应真实踩过的事，不是客套话：
     * ① Agent 会顺手改动无关文件（第三阶段的越界告警就是这么来的）；
     * ② Agent 会说"完成了"但根本没编译（RUN-10014 交出了未经编译的改动）；
     * ③ Agent 不确定时倾向于编造 API；
     * ④ Agent 开局先去同步主分支（TASK-10113：第一步就是
     *    {@code git merge --ff-only origin/v2.x}，撞上审批、没人点、过期，任务直接死，
     *    一个字节的需求都没做）。根因是没人告诉它"你在一份独立的工作副本里，
     *    同步主分支不是你的活"—— 它按人类的习惯先 update 了一遍仓库。
     * 抽成常量是为了让新增步骤模板时不会漏掉——漏掉一条就等于放弃了对应的保护。
     */
    private static final String CONSTRAINTS =
            "\n执行要求：\n"
                    + "1. 只修改完成本需求所必需的文件，不要顺手重构无关代码。\n"
                    + "2. 改完必须自己验证能编译（有构建命令就执行），不要把未经编译的改动当成完成。\n"
                    + "3. 不确定的 API 或行为请先读代码确认，不要臆造。\n"
                    + "4. 你当前在一份独立的工作副本里，当前分支已经是干活的地方。"
                    + "不要切换分支、不要合并或变基到主分支、不要 push —— "
                    + "改动跟着这份工作副本走，合并回主分支由系统在你交付之后统一处理。\n"
                    + "5. 最后用一两句话说明你改了什么、动了哪些文件。\n";

    private static String buildPrompt(String taskType, String req, String context) {
        StringBuilder sb = new StringBuilder();
        sb.append("任务类型：").append(TaskType.label(taskType)).append("\n");
        if (context != null) {
            sb.append("上下文：").append(context).append("，请沿用其结论。\n");
        }
        sb.append("\n用户原始需求：\n").append(req).append("\n");
        sb.append(CONSTRAINTS);
        return sb.toString();
    }
}
