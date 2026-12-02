package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.agent.runtime.PermissionPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把 {@link PermissionPolicy} 的"一律拒绝"升级成"分级处置"。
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
 * <p><b>三层策略</b>：
 * <ol>
 *   <li><b>路径越界 → 直接拒</b>，不进审批。这是硬边界 ——
 *       没有"批一下就能写到工作目录外"这种说法，那等于审批能突破隔离。</li>
 *   <li><b>高危但可授权</b>（push / merge / deploy / 危险命令）→ 建审批单挂起。</li>
 *   <li><b>普通动作</b> → 放行。</li>
 * </ol>
 */
@Component
public class ApprovalGate {

    private static final Logger log = LoggerFactory.getLogger(ApprovalGate.class);

    private final ApprovalService approvalService;
    private final PermissionPolicy policy;

    public ApprovalGate(ApprovalService approvalService, PermissionPolicy policy) {
        this.approvalService = approvalService;
        this.policy = policy;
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

        // 3) 剩下的是"高危但可授权"：挂审批单
        String command = extractCommand(params.path("toolCall"));
        String content = command.isBlank()
                ? params.path("toolCall").path("title").asText(kind)
                : command;
        String dedupKey = ApprovalService.dedupKey(runId, kind + "::" + content);

        Approval a = approvalService.request(
                classify(kind, content),
                buildTitle(kind, content),
                buildDetail(params, root, command),
                riskOf(content),
                matchedRuleOf(d.reason()),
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

    private String classify(String kind, String content) {
        String c = content.toLowerCase(Locale.ROOT);
        if (c.contains("git push")) {
            return Approval.TYPE_PUSH;
        }
        if (c.contains("git merge")) {
            return Approval.TYPE_MERGE_MAIN;
        }
        if (c.contains("mvn deploy") || c.contains("npm publish") || c.contains("docker ")) {
            return Approval.TYPE_DEPLOY;
        }
        if (c.contains("mysql ") || c.contains("mysqldump") || c.contains("redis-cli flush")) {
            return Approval.TYPE_DB_WRITE;
        }
        if ("delete".equalsIgnoreCase(kind)) {
            return Approval.TYPE_FILE_DELETE;
        }
        return Approval.TYPE_DANGEROUS_COMMAND;
    }

    private String riskOf(String content) {
        String c = content.toLowerCase(Locale.ROOT);
        // 生产库、强制推送、删除根目录这类是最高危：一旦执行不可逆
        if (c.contains("rm -rf /") || c.contains("mkfs") || c.contains("dd if=")
                || c.contains("flushall") || c.contains("--force") || c.contains("push -f")) {
            return Approval.RISK_CRITICAL;
        }
        if (c.contains("git push") || c.contains("git merge") || c.contains("mvn deploy")
                || c.contains("mysql ")) {
            return Approval.RISK_HIGH;
        }
        return Approval.RISK_MEDIUM;
    }

    private String buildTitle(String kind, String content) {
        String c = content.replaceAll("\\s+", " ").trim();
        if (c.length() > 120) {
            c = c.substring(0, 120) + "…";
        }
        return (kind.isBlank() ? "危险动作" : kind) + "：" + c;
    }

    private String buildDetail(JsonNode params, String root, String command) {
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
        return sb.toString();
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
