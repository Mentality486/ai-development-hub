package com.aihub.task.dispatch;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 匹配打分器。
 *
 * <p>为什么要有这个东西：需求明确写了"调度决策需要综合考虑能力匹配度、在线状态、任务数量、
 * 最大并发、历史成功率、执行成本、用户偏好、项目环境要求"，并且"调度结果必须记录决策原因"。
 * 如果只按"谁在线选谁"，那和轮询没区别，选错了也无法复盘。
 *
 * <p>打分是**可解释**的：每个候选人都带回一段明细（能力多少分、成功率多少、负载多少），
 * 落到 hub_task.dispatch_reason 里，事后能回答"当初为什么没选 Codex"。
 *
 * <p>硬规则先于打分：不在线、已停用、满载的 Agent 直接淘汰，不参与排序。
 * 这一层不能交给权重去"软性偏好"——一个不可用的 Agent 无论能力多高都不能被选中。
 */
public final class DispatchScorer {

    /**
     * 五项权重的出厂默认值，合计 100。
     *
     * <p>这些值现在只是"兜底"，真正生效的权重在 {@code hub_setting} 里，可以在
     * 后台「调度规则」页改完立即生效。保留常量的意义：迁移没跑、表被清、有人手工
     * 删了行的时候，调度照样按这套老值工作，不会因为读不到配置就派不出任务。
     */
    public static final int W_CAPABILITY = 40;
    public static final int W_SUCCESS = 25;
    public static final int W_LOAD = 15;
    public static final int W_PREFERENCE = 12;
    public static final int W_COST = 8;

    /**
     * 一套权重。
     *
     * <p>单独成 record 而不是在打分循环里读五次配置：那样一次调度可能用到
     * 前后不一致的权重（读到第三个时别人刚改过），算出来的分数无法解释，
     * 落进 dispatch_reason 的明细也会自相矛盾。
     */
    public record Weights(int capability, int success, int load, int preference, int cost) {

        public static final Weights DEFAULT =
                new Weights(W_CAPABILITY, W_SUCCESS, W_LOAD, W_PREFERENCE, W_COST);

        public int total() {
            return capability + success + load + preference + cost;
        }

        /** 从配置读一套权重，缺项按默认值补。 */
        public static Weights from(SettingReader reader) {
            if (reader == null) {
                return DEFAULT;
            }
            return new Weights(
                    reader.intValue(SettingKeys.W_CAPABILITY, W_CAPABILITY),
                    reader.intValue(SettingKeys.W_SUCCESS, W_SUCCESS),
                    reader.intValue(SettingKeys.W_LOAD, W_LOAD),
                    reader.intValue(SettingKeys.W_PREFERENCE, W_PREFERENCE),
                    reader.intValue(SettingKeys.W_COST, W_COST));
        }
    }

    /** 执行成本相对值：越大越贵。中转模型统一计 1，保留接口以便未来接不同计费。 */
    private static final Map<String, Integer> COST_WEIGHT = Map.of(
            "claude-code", 1,
            "codex", 1,
            "opencode", 1
    );

    private DispatchScorer() {
    }

    /**
     * 一个候选 Agent 的打分结果。
     *
     * @param agentId   Agent 主键
     * @param agentKey  claude-code / codex / opencode
     * @param score     综合得分 0-100，一位小数
     * @param detail    可读的明细，直接写进 dispatch_reason
     * @param eligible  是否通过硬规则
     * @param reason    不合格的原因（eligible=false 时有值）
     */
    public record Candidate(Long agentId, String agentKey, String displayName, double score,
                            String detail, boolean eligible, String reason) {
    }

    /**
     * 对全部候选打分并排序。
     *
     * @param agents       全部启用的 Agent
     * @param capsByAgent  agentId → 能力列表
     * @param taskType     任务类型（决定主能力码）
     * @param preferredKey 用户指定的偏好 Agent，可为 null
     */
    public static List<Candidate> score(List<AgentRegistry> agents,
                                        Map<Long, List<AgentCapability>> capsByAgent,
                                        String taskType,
                                        String preferredKey) {
        return score(agents, capsByAgent, taskType, preferredKey, Weights.DEFAULT);
    }

    /** 带权重的版本。调度器走这个，测试与历史调用点走上面那个默认权重重载。 */
    public static List<Candidate> score(List<AgentRegistry> agents,
                                        Map<Long, List<AgentCapability>> capsByAgent,
                                        String taskType,
                                        String preferredKey,
                                        Weights w) {
        Weights weights = w == null ? Weights.DEFAULT : w;
        String primaryCode = com.aihub.task.entity.TaskType.capabilityOf(taskType);
        List<Candidate> out = new ArrayList<>();
        for (AgentRegistry a : agents) {
            if (a == null) {
                continue;
            }
            // ---- 硬规则：不可用的一律淘汰 ----
            if (Boolean.FALSE.equals(a.getEnabled())) {
                out.add(new Candidate(a.getId(), a.getAgentKey(), a.getDisplayName(), 0, "", false, "已停用"));
                continue;
            }
            if (!AgentStatus.dispatchable(a.getStatus())) {
                out.add(new Candidate(a.getId(), a.getAgentKey(), a.getDisplayName(), 0, "",
                        false, "状态为" + AgentStatus.label(a.getStatus()) + "，不可调度"));
                continue;
            }
            int cur = a.getCurrentSessions() == null ? 0 : a.getCurrentSessions();
            int max = a.getMaxConcurrency() == null ? 1 : a.getMaxConcurrency();
            if (cur >= max) {
                out.add(new Candidate(a.getId(), a.getAgentKey(), a.getDisplayName(), 0, "",
                        false, "已达最大并发 " + max));
                continue;
            }

            // ---- 四项软指标 ----
            List<AgentCapability> caps = capsByAgent.getOrDefault(a.getId(), List.of());
            int capScore = capWeightOf(caps, primaryCode);
            double successRate = successRate(a);
            double loadRatio = (double) cur / Math.max(1, max);

            double capPart = weights.capability() * (capScore / 100.0);
            // 没有历史数据时给中位数而不是 0 分：新 Agent 不该因为"还没跑过"被判死
            double successPart = weights.success() * successRate;
            double loadPart = weights.load() * (1.0 - loadRatio);
            double prefPart = preferredKey != null && preferredKey.equals(a.getAgentKey())
                    ? weights.preference() : 0;
            int cost = COST_WEIGHT.getOrDefault(a.getAgentKey(), 1);
            double costPart = weights.cost() * (1.0 / Math.max(1, cost));

            double total = capPart + successPart + loadPart + prefPart + costPart;

            String detail = String.format(
                    "能力(%s) %d/100×%d%%=%.1f; 成功率 %.0f%%×%d%%=%.1f; 负载 %d/%d×%d%%=%.1f; 偏好 %.1f; 成本 %.1f",
                    primaryCode, capScore, weights.capability(), capPart,
                    successRate * 100, weights.success(), successPart,
                    cur, max, weights.load(), loadPart,
                    prefPart, costPart);

            out.add(new Candidate(a.getId(), a.getAgentKey(), a.getDisplayName(),
                    Math.round(total * 10) / 10.0, detail, true, null));
        }
        out.sort(Comparator
                .comparing(Candidate::eligible).reversed()
                .thenComparing(Comparator.comparingDouble(Candidate::score).reversed())
                .thenComparing(c -> c.agentKey() == null ? "" : c.agentKey()));
        return out;
    }

    /**
     * 历史成功率。
     *
     * <p>无历史数据时返回 0.6：既不为 0（会把新 Agent 永久排到最后），
     * 也不为 1（会让新 Agent 无理由压过稳定老手）。
     */
    public static double successRate(AgentRegistry a) {
        int ok = a.getSuccessCount() == null ? 0 : a.getSuccessCount();
        int bad = a.getFailCount() == null ? 0 : a.getFailCount();
        int total = ok + bad;
        if (total == 0) {
            return 0.6;
        }
        return (double) ok / total;
    }

    private static int capWeightOf(List<AgentCapability> caps, String code) {
        for (AgentCapability c : caps) {
            if (code.equals(c.getCapabilityCode())) {
                if (Boolean.FALSE.equals(c.getSupported())) {
                    return 0;
                }
                return c.getWeight() == null ? 0 : c.getWeight();
            }
        }
        // 没有声明这项能力 → 0 分，而不是"平均分"。缺能力就是缺能力
        return 0;
    }

    /** 把候选列表转成调度原因文本，直接落库。 */
    public static String explain(List<Candidate> ranked, Candidate chosen, String preferredKey) {
        return explain(ranked, chosen, preferredKey, Weights.DEFAULT);
    }

    /** 带权重的版本：原因文本里要写出本次真正生效的权重，否则复盘时对不上分数。 */
    public static String explain(List<Candidate> ranked, Candidate chosen, String preferredKey,
                                 Weights w) {
        Weights weights = w == null ? Weights.DEFAULT : w;
        StringBuilder sb = new StringBuilder();
        sb.append("选中 ").append(chosen.displayName()).append("（").append(chosen.agentKey())
                .append("），综合得分 ").append(chosen.score()).append("。\n");
        if (preferredKey != null && !preferredKey.isBlank()) {
            sb.append("用户指定偏好：").append(preferredKey).append("\n");
        }
        sb.append("评分依据：").append(chosen.detail()).append("\n");
        sb.append("权重配置：能力匹配 ").append(weights.capability())
                .append("% / 历史成功率 ").append(weights.success())
                .append("% / 当前负载 ").append(weights.load())
                .append("% / 用户偏好 ").append(weights.preference())
                .append("% / 执行成本 ").append(weights.cost()).append("%\n");
        sb.append("候选排序：");
        Map<String, String> seen = new LinkedHashMap<>();
        for (Candidate c : ranked) {
            seen.put(c.agentKey() + "#" + c.eligible(),
                    c.eligible() ? c.score() + " 分" : "淘汰（" + c.reason() + "）");
        }
        sb.append(String.join("；", seen.entrySet().stream()
                .map(e -> e.getKey().replace("#true", "").replace("#false", " ✗") + " " + e.getValue())
                .toList()));
        return sb.toString();
    }
}
