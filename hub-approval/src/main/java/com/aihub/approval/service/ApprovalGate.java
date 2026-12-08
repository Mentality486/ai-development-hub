package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.agent.runtime.AgentTrust;
import com.aihub.agent.runtime.PermissionPolicy;
import com.aihub.agent.runtime.TrustLevel;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 把 {@link PermissionPolicy} 的"命中规则就拦"升级成"按严重程度分级处置"。
 *
 * <p><b>为什么需要这个中间层</b>：{@code PermissionPolicy} 是纯判定、不碰数据库的，
 * 这让它很容易单测（{@code PermissionPolicyTest} 全绿就是靠这个）。但"要不要挂起等人批"
 * 需要写库、需要知道任务上下文，这些不该塞进纯判定类里。
 *
 * <p>所以分成两层：
 * <ul>
 *   <li>{@code PermissionPolicy} —— 纯函数式判定，回答"这是什么性质的动作"；</li>
 *   <li>{@code ApprovalGate} —— 有状态，回答"这个动作现在能放行吗，不能的话挂一张单"。</li>
 * </ul>
 *
 * <p><b>四层策略</b>：
 * <ol>
 *   <li><b>路径越界 → 直接拒</b>，不进审批。这是硬边界 ——
 *       没有"批一下就能写到工作目录外"这种说法，那等于审批能突破隔离。</li>
 *   <li><b>只读、工作区内编辑 → 放行</b>。这类动作靠 {@code git diff} 就能审，
 *       再要一次人工点头只是重复劳动。</li>
 *   <li><b>按信任级别决定的中间地带</b>（本地容器、删除、装依赖）→ 严格的 Agent 要批，
 *       信任的 Agent 放行。</li>
 *   <li><b>出仓库的动作</b>（push / merge / deploy / 生产库 / 集群）→ 一律要批，
 *       不分信任级别。影响的是别人，而这个系统里没有"别人"能给这一次点击作保。</li>
 * </ol>
 */
@Component
public class ApprovalGate {

    private static final Logger log = LoggerFactory.getLogger(ApprovalGate.class);

    private final ApprovalService approvalService;
    private final PermissionPolicy policy;

    /**
     * 查 Agent 信任级别。没有实现方时用 {@link AgentTrust#STANDARD}。
     *
     * <p>用 {@code @Autowired(required = false)} 的可空构造参数而不是 {@code ObjectProvider}：
     * 这个类在 {@code ApprovalGateTest} 里是手工 {@code new} 的，那 10 个用例不该为了
     * 一个可选依赖去搭 mock；而缺省值本身就是有意义的（标准级别）。
     */
    private final AgentTrust agentTrust;

    public ApprovalGate(ApprovalService approvalService, PermissionPolicy policy) {
        this(approvalService, policy, AgentTrust.STANDARD);
    }

    @Autowired
    public ApprovalGate(ApprovalService approvalService, PermissionPolicy policy,
                        AgentTrust agentTrust) {
        this.approvalService = approvalService;
        this.policy = policy;
        this.agentTrust = agentTrust == null ? AgentTrust.STANDARD : agentTrust;
    }

    /** 取这次执行所属 Agent 的信任级别；查不到或出错一律按标准级别。 */
    private TrustLevel trustLevelOf(String agentKey) {
        try {
            return agentTrust.of(agentKey);
        } catch (RuntimeException e) {
            log.warn("查 Agent {} 的信任级别失败，按标准级别处理：{}", agentKey, e.getMessage());
            return TrustLevel.STANDARD;
        }
    }

    /** 风险档的中文名，给用户看的那句话里用。 */
    static String riskLabel(PermissionPolicy.Risk risk) {
        return switch (risk) {
            case NONE -> "只读";
            case WORKSPACE -> "工作区内改动";
            case LOCAL_INFRA -> "本机环境操作";
            case DESTRUCTIVE -> "破坏性操作";
            case PUBLISH -> "会影响到外部";
            case BOUNDARY -> "越过工作目录";
        };
    }

    /**
     * 处置结论。
     *
     * @param allowed     是否立即放行
     * @param approval    需要审批时非空（已建好的单子）
     * @param reason      给用户看的一句话
     * @param hardDenied  是否是"硬拒绝"（路径越界这类，连申请都不给）
     */
    public record Verdict(boolean allowed, Approval approval, String reason, boolean hardDenied) {
        static Verdict allow(String reason) {
            return new Verdict(true, null, reason, false);
        }

        static Verdict deny(String reason) {
            return new Verdict(false, null, reason, true);
        }

        static Verdict needApproval(Approval a, String reason) {
            return new Verdict(false, a, reason, false);
        }
    }

    /**
     * 处置一次权限请求。
     *
     * @param params   ACP 的 {@code session/request_permission} 参数
     * @param root     本次执行的工作目录
     * @param runId    执行 ID（用于幂等键）
     * @param taskId   任务 ID（可空）
     * @param taskNo   任务号（可空）
     * @param agentKey 哪个 Agent 发起的
     */
    public Verdict gate(JsonNode params, String root, Long runId, Long taskId,
                        String taskNo, String agentKey) {
        PermissionPolicy.Decision d = policy.decide(params, root);
        String kind = params.path("toolCall").path("kind").asText("");

        // 1) 硬拒绝：路径越界等。这类不能靠审批突破，否则隔离就没意义了。
        if (!d.allowed() && d.risky() && isBoundaryViolation(d.reason())) {
            return Verdict.deny(d.reason());
        }

        // 2) 放行
        if (d.allowed()) {
            return Verdict.allow(d.reason());
        }

        // 3) 命中规则，但按「这个动作有多严重 × 跑它的 Agent 有多可信」判断要不要人点头。
        //
        // 之前的逻辑是"命中规则一律建单"，于是 `find xxx/docker -type f`（纯只读）
        // 与 `git push origin main` 走同一道门。实测 27 张单里 26 张是前者 ——
        // 人一天点十几张之后就不再读了，那一张真危险的也会被顺手点掉。
        // 审批失效比审批缺失更糟：它让人以为自己把过关了。
        TrustLevel trust = trustLevelOf(agentKey);
        if (!trust.needsApproval(d.risk())) {
            log.info("按信任级别放行 [{}] {} risk={}：{}", agentKey, trust, d.risk(), d.reason());
            return Verdict.allow(d.reason() + "（" + trust.label() + "级 Agent，"
                    + riskLabel(d.risk()) + "不需人工审批）");
        }

        // 4) 剩下的是"高危但可授权"：挂审批单
        String command = extractCommand(params.path("toolCall"));
        String content = command.isBlank()
                ? params.path("toolCall").path("title").asText(kind)
                : command;
        String rule = matchedRuleOf(d.reason());

        // 聚合键按「一次执行」算，不按规则、也不按命令原文。
        //
        // 演进过程记在这里，免得以后有人又把它拆回去：
        //   最早按命令原文 —— 命令差一个参数就是一张新单；
        //   后来按「执行 + 规则」—— 实测 TASK-10112 一次执行仍挂六张；
        //   现在按「执行」—— 一次"改个小 bug"最多一张单，后续请求都往里追加。
        //   用户的原话是"简单的问题就不要生成审批单"。
        //
        // 但幂等键仍按命令原文算，两件事不能混：
        //   聚合 —— 把同一批请并进一张单，只看 PENDING 的
        //   幂等 —— Agent 重试同一条命令时认出"这就是刚才那张单"，含已批过的
        // 如果拿聚合键当幂等键，批过一次之后本次执行里**任何**命令都会被自动放行 ——
        // 那等于批了 `docker compose ps` 就批了 `docker compose down`。
        String dedupKey = ApprovalService.dedupKey(runId, kind + "::" + content);

        String myLevel = riskLevelOf(d.risk());
        Approval pending = approvalService.findPendingByRun(runId);
        // 危险等级比那张单高就不并进去，另开一张。
        //
        // 否则会出现这种事：人看到一张写着"起个容器"的中危单点了同意，
        // 而这条 push 在后台被并进了同一张单 —— 他有史以来第一次"批准了 push"
        // 却从没在屏幕上见过这个词。宁可多一张单，也不能让这种顺手点掉发生。
        if (canMergeInto(pending, myLevel)
                && approvalService.mergeInto(pending.getId(), content, rule)) {
            log.info("同类请求并入审批单 {}：{}", pending.getApprovalNo(), content);
            return Verdict.needApproval(pending,
                    "这个操作需要人工审批（审批单 " + pending.getApprovalNo()
                            + "）：本次执行里已有待审批的请求，已并入同一张单：" + d.reason());
        }

        Approval a = approvalService.request(
                classify(kind, content, d.risk()),
                buildTitle(kind, content),
                buildDetail(params, root, command, d.risk()),
                riskLevelOf(d.risk()),
                rule,
                Approval.REQUESTER_AGENT,
                agentKey,
                taskId, taskNo, runId, null,
                dedupKey,
                null);

        // 如果这张单之前已经批过了（幂等命中且状态是 APPROVED），直接放行 ——
        // 否则 Agent 重试时会被同一张已批的单再挡一次，白等一轮。
        if (Approval.STATUS_APPROVED.equals(a.getStatus())) {
            log.info("审批单 {} 此前已批准，直接放行", a.getApprovalNo());
            return Verdict.allow("已获批准（审批单 " + a.getApprovalNo() + "）");
        }
        if (Approval.STATUS_REJECTED.equals(a.getStatus())) {
            return Verdict.deny("此前已驳回这张申请（审批单 " + a.getApprovalNo() + "），不能执行：" + d.reason());
        }

        return Verdict.needApproval(a,
                "这个操作需要人工审批（审批单 " + a.getApprovalNo() + "）：" + d.reason());
    }

    /**
     * 这条请求能不能并进那张待审批单。
     *
     * <p>判据只有一条：新请求的风险等级不能高于那张单 —— 一张单能代表多危险的事，
     * 取决于所有被并进来的请求里最危险的那条。往中危单里塞高危请求会让审批单的
     * 标题与实际内容脱节：人看着"起个容器"点了同意，实际批出去的是 `git push`。
     *
     * <p>单子不存在时返回 false（调用方照常建单）。
     */
    static boolean canMergeInto(Approval pending, String requestRiskLevel) {
        return pending != null && riskRank(requestRiskLevel) <= riskRank(pending.getRiskLevel());
    }

    /**
     * 风险等级的可比较形式，只用于"能不能并进同一张单"。
     *
     * <p>认不出的等级按最高算：数据库里存的是字符串，将来加了新档而这个方法
     * 没跟着改时，宁可多建一张单，也不要把它并进一张低危单里。
     */
    static int riskRank(String level) {
        if (level == null) {
            return 4;
        }
        return switch (level) {
            case Approval.RISK_LOW -> 1;
            case Approval.RISK_MEDIUM -> 2;
            case Approval.RISK_HIGH -> 3;
            default -> 4;
        };
    }

    /**
     * 是否属于"边界违规" —— 即无论谁批都不该放行的。
     *
     * <p>判据看原因文本里有没有"工作目录之外"。这有点脆（依赖措辞），
     * 但比给 {@code PermissionPolicy.Decision} 加一个字段更小的改动，
     * 且那边已有单测钉住措辞。若将来措辞变了，{@code ApprovalGateTest} 会挂。
     */
    static boolean isBoundaryViolation(String reason) {
        return reason != null && (reason.contains("工作目录之外")
                || reason.contains("未提供可校验的路径"));
    }

    /**
     * 审批单的分类。用途只有一个：让审批中心的人一眼看出"这是哪一类决定"。
     *
     * <p>参数从 {@code content} 换成 {@code risk}：原来靠命令里有没有 "docker " 来判
     * {@code TYPE_DEPLOY}，于是 {@code find xxx/docker -type f} 被打成"部署"，
     * 而"部署"这个字眼会让人以为要动线上，实际只是列了个目录。
     * 现在分类按动作性质走，只有真的要出仓库才算部署。
     */
    private String classify(String kind, String content, PermissionPolicy.Risk risk) {
        if (risk == PermissionPolicy.Risk.PUBLISH) {
            String c = content.toLowerCase(Locale.ROOT);
            if (c.contains("git push")) {
                return Approval.TYPE_PUSH;
            }
            if (c.contains("git merge") || c.contains("git rebase")) {
                return Approval.TYPE_MERGE_MAIN;
            }
            if (c.contains("mvn deploy") || c.contains("npm publish")
                    || c.contains("pnpm publish") || c.contains("gradle publish")
                    || c.contains("kubectl") || c.contains("helm")) {
                return Approval.TYPE_DEPLOY;
            }
            if (c.contains("mysql ") || c.contains("psql ") || c.contains("mongosh")
                    || c.contains("mysqldump") || c.contains("redis-cli")) {
                return Approval.TYPE_DB_WRITE;
            }
            return Approval.TYPE_DANGEROUS_COMMAND;
        }
        if ("delete".equalsIgnoreCase(kind) || risk == PermissionPolicy.Risk.DESTRUCTIVE) {
            return Approval.TYPE_FILE_DELETE;
        }
        return Approval.TYPE_DANGEROUS_COMMAND;
    }

    /**
     * 按判定出来的风险档定审批单的告警级别。
     *
     * <p>不再看命令里出现了什么词：那个判断已经在 {@code PermissionPolicy} 里做过一次，
     * 在这里按同一批关键字再猜一遍，两边口径迟早会分叉 ——
     * 出现过 {@code find xxx/docker -type f} 被打成 DEPLOY 的事，因为命令里有个 "docker "。
     */
    // 把政策里的 Risk 映射成审批单上给人看的严重程度。
    static String riskLevelOf(PermissionPolicy.Risk risk) {
        return switch (risk) {
            case NONE, WORKSPACE -> Approval.RISK_LOW;
            case LOCAL_INFRA -> Approval.RISK_MEDIUM;
            case DESTRUCTIVE -> Approval.RISK_HIGH;
            case PUBLISH -> Approval.RISK_CRITICAL;
            case BOUNDARY -> Approval.RISK_CRITICAL;
        };
    }

    private String buildTitle(String kind, String content) {
        String c = content.replaceAll("\\s+", " ").trim();
        if (c.length() > 120) {
            c = c.substring(0, 120) + "…";
        }
        return (kind.isBlank() ? "危险动作" : kind) + "：" + c;
    }

    private String buildDetail(JsonNode params, String root, String command,
                               PermissionPolicy.Risk risk) {
        StringBuilder sb = new StringBuilder();
        sb.append("工作目录：").append(root).append('\n');
        JsonNode tc = params.path("toolCall");
        if (!tc.path("title").asText("").isBlank()) {
            sb.append("动作标题：").append(tc.path("title").asText()).append('\n');
        }
        if (!command.isBlank()) {
            sb.append("命令原文：\n").append(command).append('\n');
        }
        JsonNode locs = tc.path("locations");
        if (locs.isArray() && !locs.isEmpty()) {
            sb.append("涉及路径：\n");
            locs.forEach(n -> sb.append("  ").append(n.path("path").asText("")).append('\n'));
        }
        String impact = impactOf(risk);
        if (impact != null) {
            sb.append("批准后会发生：").append(impact).append('\n');
        }
        return sb.toString();
    }

    /**
     * 一句话说清"批了之后会发生什么"。
     *
     * <p><b>为什么加这一段</b>：修复前审批单里只有命令原文，人要点下去之前得自己
     * 判断"git push origin main 到底推了哪儿"。实测结果是没人愿意读 ——
     * 审批单统计里 EXPIRED 11 张，比 APPROVED 的 5 张还多一倍。
     * 过期的单不该被当成"没人管"，它更像"看不懂所以拖着"。
     *
     * <p>按风险档位给，不按命令内容硬猜：档位是 {@link PermissionPolicy} 依据
     * 命令本身定的，比在审批层再猜一遍可靠；而这一句只需要回答"要不要紧"。
     */
    static String impactOf(PermissionPolicy.Risk risk) {
        return switch (risk) {
            case NONE -> null;
            case WORKSPACE -> "只改动本任务工作区里的文件，可以从版本库回滚，不影响别人。";
            case LOCAL_INFRA -> "只影响本机（依赖下载、构建产物、本机服务状态这类），"
                    + "不推代码、不改别人能看到的东西。";
            case DESTRUCTIVE -> "会删除或覆盖本机已有内容，一部分可能无法自动恢复"
                    + "（例如未提交的改动）。确认这些内容确实可以丢再批准。";
            case PUBLISH -> "会把结果推给别人（远端仓库、镜像仓库、线上服务）。"
                    + "一旦推出去，收不回来，别人会立刻看到。";
            case BOUNDARY -> "这个动作超出了任务工作区，属于隔离边界之外，"
                    + "正常情况下不该放行。";
        };
    }

    /** 从拒绝原因里抠出命中的规则片段，便于回答"为什么这条要审批"。 */
    private String matchedRuleOf(String reason) {
        if (reason == null) {
            return null;
        }
        int i = reason.indexOf("命中规则");
        if (i < 0) {
            return null;
        }
        return reason.substring(i, Math.min(reason.length(), i + 120));
    }

    private String extractCommand(JsonNode toolCall) {
        JsonNode raw = toolCall.path("rawInput");
        for (String field : new String[]{"command", "cmd", "shell", "script"}) {
            String v = raw.path(field).asText("");
            if (!v.isBlank()) {
                return v;
            }
        }
        JsonNode arr = raw.path("command");
        if (arr.isArray() && !arr.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            arr.forEach(n -> sb.append(n.asText("")).append(' '));
            return sb.toString().trim();
        }
        return "";
    }
}
