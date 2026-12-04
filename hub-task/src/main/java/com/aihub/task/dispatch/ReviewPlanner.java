package com.aihub.task.dispatch;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskType;

import java.util.List;
import java.util.Locale;

/**
 * 决定"这次任务要不要复核、复核谁、让复核者看什么"，以及"复核者说的那句话算不算通过"。
 *
 * <p>抽成无依赖的静态类而不是写进 {@code TaskDispatcher}：那个方法要十来个依赖才能跑，
 * 测它等于测 mock 编排；而"该不该复核/给复核者看什么/结论怎么判"恰恰是最容易写错、
 * 也最该被钉住的部分。
 *
 * <p>背景：复核者这条线此前只走了一半。{@code TaskService} 按得分挑了第二个 Agent 并写了
 * {@code hub_task_agent} 记录，但全仓 {@code ROLE_REVIEWER} 只有定义和赋值两处引用，
 * 执行路径从没读过它 —— 库里三条复核记录全停在 ASSIGNED，一次都没跑过。
 * 界面写着"复核者：Claude Code"，实际只有主 Agent 干完活。
 *
 * <p>补上执行路径之后还有第二个问题：复核结论是一段自由文本，<b>只被拼进执行报告</b>，
 * 不参与任何判定。于是复核跑与不跑、说好说坏，任务都是 SUCCESS —— 那它仍然是个装饰。
 * 所以这里多了一层 {@link Verdict}：把结论解析成三档，让调度侧能据此决定要不要放行。
 */
public final class ReviewPlanner {

    private ReviewPlanner() {
    }

    /**
     * 复核结论的三种可用取值。
     *
     * <p>刻意只有三档，不做打分：模型给分数是不可复核的（同一个改动问两次能得到 8 分和 6 分），
     * 而这里要的是一个能写进判定的、含义明确的结论。
     */
    public enum Verdict {
        /** 明确说可以接受。 */
        PASS,
        /** 提到了问题但没有明确下结论，或者只是"可以考虑改改"这类软意见。 */
        CONCERN,
        /** 明确说有问题。 */
        REJECT,
        /** 复核根本没跑成，或者说了半天没有结论句。 */
        NONE;

        /** 是否明确否决。只有这一档会改变任务终态。 */
        public boolean blocking() {
            return this == REJECT;
        }

        public String label() {
            return switch (this) {
                case PASS -> "可接受";
                case CONCERN -> "有疑虑";
                case REJECT -> "有问题";
                case NONE -> "未给出结论";
            };
        }
    }

    /** 复核计划：由谁复核、给它下发什么。 */
    public record Plan(Long agentId, String agentKeyHint, String prompt) {
    }

    /** 复核结果：结论原文 + 解析出来的判定。 */
    public record Outcome(String text, Verdict verdict) {
        public static Outcome none(String why) {
            return new Outcome(why, Verdict.NONE);
        }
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
        TaskAgent reviewer = findReviewer(participants);
        if (reviewer == null || reviewer.getAgentId() == null) {
            return null;
        }
        return new Plan(reviewer.getAgentId(), null,
                prompt(task, buildResult, testResult));
    }

    /**
     * 复核没跑成时，给用户一句说得清原因的话。
     *
     * <p>此前 {@code plan()} 返回 null 就静默跳过了。实测 TASK-10106 是 MEDIUM 任务、
     * 也成功了，却一条复核记录都没有 —— 因为它建任务时只有一个候选 Agent，
     * 挑不出第二个人复核。页面上看不出任何异常，事后再查也无从得知"这次为什么没复核"。
     * 跳过可以有理由，但不能没有痕迹。
     */
    public static String explainSkip(HubTask task, List<TaskAgent> participants) {
        if (task == null) {
            return null;
        }
        if (TaskType.SIMPLE.equals(task.getComplexity())) {
            return null; // 简单任务本来就不复核，不值得每次写一行日志
        }
        // 必须区分「压根没有复核者记录」和「有记录但已经跑过」：前者是派发阶段就没挑出
        // 第二个人，后者是这一轮不该重复复核。两者给用户的行动建议完全不同。
        TaskAgent anyReviewer = null;
        if (participants != null) {
            for (TaskAgent ta : participants) {
                if (ta != null && TaskAgent.ROLE_REVIEWER.equals(ta.getRole())) {
                    anyReviewer = ta;
                    break;
                }
            }
        }
        if (anyReviewer == null) {
            return "没有可用的复核者：这个任务派发时只有一个候选 Agent，"
                    + "没有第二个模型可以独立检查。本次不做复核。";
        }
        if (!TaskAgent.STATUS_ASSIGNED.equals(anyReviewer.getStatus())) {
            return "复核者上一次已经执行过（状态 " + anyReviewer.getStatus() + "），本轮不重复复核。";
        }
        return null;
    }

    private static TaskAgent findReviewer(List<TaskAgent> participants) {
        for (TaskAgent ta : participants) {
            if (ta == null || !TaskAgent.ROLE_REVIEWER.equals(ta.getRole())) {
                continue;
            }
            // 只挑还没跑过的。复核者若已被标成 DONE/FAILED/RUNNING，
            // 再派一次会让 agent_id 上出现两条互相矛盾的执行记录。
            if (!TaskAgent.STATUS_ASSIGNED.equals(ta.getStatus())) {
                continue;
            }
            return ta;
        }
        return null;
    }

    /** 无法解析出结论时的判定：既不当通过也不当否决，只标"未给出结论"。 */
    private static final List<String> NEGATIVE = List.of(
            "有问题", "不可接受", "不能接受", "不可以接受", "需要修改", "必须修改",
            "存在缺陷", "有缺陷", "不建议合并", "存在风险");

    /**
     * 注意 NEGATIVE 必须排在 POSITIVE 前面：「不可以接受」里含「可以接受」，
     * 反过来判会把一句明确的否决读成通过 —— 这是最危险的一种错。
     */
    private static final List<String> POSITIVE = List.of(
            "可以接受", "没问题", "未发现问题", "无问题", "可以合并");

    /** 结论行的几种写法：「结论：X」「结论: X」「**结论**：X」。 */
    private static final java.util.regex.Pattern CONCLUSION_LINE = java.util.regex.Pattern.compile(
            "^\\s*[*#\\s]*结论[*#\\s]*[：:]\\s*(.+)$", java.util.regex.Pattern.MULTILINE);

    /**
     * 把复核者的输出解析成判定。
     *
     * <p><b>为什么优先看「结论：」那一行</b>：复核 prompt 明确要求最后用一句结论收尾，
     * 而正文里几乎必然出现"有没有问题""这段有问题的地方在于"这类词。只在全文里
     * {@code contains("有问题")} 会把一篇"整体可以接受，只有一处变量名有问题"的复核
     * 判成否决 —— 那会让复核变成随机否决器。
     */
    public static Verdict parse(String output) {
        if (output == null || output.isBlank()) {
            return Verdict.NONE;
        }
        String text = output.trim();
        String conclusion = lastConclusionLine(text);
        if (conclusion != null) {
            if (containsAny(conclusion, NEGATIVE)) {
                return Verdict.REJECT;
            }
            if (containsAny(conclusion, POSITIVE)) {
                return Verdict.PASS;
            }
        }
        // 没有结论行：正文提到了问题 → 有疑虑（不否决，但要让人看见）；
        // 正文只是正面表述 → 仍算未给出结论，因为没有落成结论。
        if (containsAny(text, NEGATIVE)) {
            return Verdict.CONCERN;
        }
        return Verdict.NONE;
    }

    private static String lastConclusionLine(String text) {
        java.util.regex.Matcher m = CONCLUSION_LINE.matcher(text);
        String last = null;
        while (m.find()) {
            last = m.group(1);
        }
        return last;
    }

    private static boolean containsAny(String s, List<String> words) {
        String lower = s.toLowerCase(Locale.ROOT);
        for (String w : words) {
            if (lower.contains(w.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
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
        sb.append("\n最后请逐条列出具体位置和原因（没有问题就直接说没有），");
        sb.append("并在**最后一行**单独写一句结论，格式必须是下面两种之一：\n");
        sb.append("结论：可以接受\n");
        sb.append("结论：有问题\n");
        sb.append("（这一行会被系统解析，用来决定任务是否放行；请只输出这一种写法，不要加别的字。）");
        return sb.toString();
    }

    private static String text(String s) {
        return s == null || s.isBlank() ? "（无）" : s.trim();
    }
}
