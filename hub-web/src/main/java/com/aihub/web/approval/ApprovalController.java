package com.aihub.web.approval;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.service.ApprovalExpiryJob;
import com.aihub.approval.service.ApprovalService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.R;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批中心接口（需求"模块十 Web 后台"第 13 项）。
 *
 * <p>这个页面要能回答三个问题：
 * <ol>
 *   <li><b>有什么在等我</b> —— 待办列表，按风险排序，一眼看出哪张最急；</li>
 *   <li><b>它到底要做什么</b> —— 完整命令原文、涉及路径、命中的规则；</li>
 *   <li><b>之前发生过什么</b> —— 动作流水（谁在什么时候批/拒过）。</li>
 * </ol>
 *
 * <p><b>操作人从登录态取，不从请求体取</b>：如果让前端传"我是谁"，
 * 审计就成了摆设 —— 任何人都能传别人的名字。
 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private final ApprovalService approvalService;
    private final ApprovalExpiryJob expiryJob;
    private final AuditService audit;

    public ApprovalController(ApprovalService approvalService, ApprovalExpiryJob expiryJob,
                              AuditService audit) {
        this.approvalService = approvalService;
        this.expiryJob = expiryJob;
        this.audit = audit;
    }

    /**
     * 列表。
     *
     * @param status PENDING 只看待办；为空看全部
     */
    @GetMapping
    public R<Map<String, Object>> list(@RequestParam(required = false) String status,
                                       @RequestParam(defaultValue = "50") int limit) {
        List<Approval> items = Approval.STATUS_PENDING.equalsIgnoreCase(status)
                ? approvalService.pending()
                : approvalService.recent(limit);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("pendingCount", expiryJob.pendingCount());
        // 顺手给出每张单的状态中文名，前端不用自己维护一套翻译
        Map<String, String> labels = new LinkedHashMap<>();
        for (Approval a : items) {
            labels.put(a.getApprovalNo(), ApprovalService.label(a.getStatus()));
        }
        m.put("statusLabels", labels);
        return R.ok(m);
    }

    /** 详情：主表 + 完整动作轨迹。 */
    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        return R.ok(approvalService.detail(id));
    }

    @PostMapping("/{id}/approve")
    public R<Approval> approve(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        String note = body == null ? null : body.get("note");
        Approval a = approvalService.approve(id, currentOperator(), note);
        // 批准 = 授权一个原本被拦下的危险动作，是最该留痕的一类操作
        audit.ok(AuditLog.ACTION_APPROVE, AuditLog.TARGET_APPROVAL, a.getApprovalNo(),
                "批准 " + a.getApprovalNo() + "：" + a.getTitle(),
                "附言：" + (note == null ? "（无）" : note) + "；风险：" + a.getRiskLevel());
        return R.ok(a, "已批准");
    }

    @PostMapping("/{id}/reject")
    public R<Approval> reject(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        String note = body == null ? null : body.get("note");
        Approval a = approvalService.reject(id, currentOperator(), note);
        audit.ok(AuditLog.ACTION_REJECT, AuditLog.TARGET_APPROVAL, a.getApprovalNo(),
                "驳回 " + a.getApprovalNo() + "：" + a.getTitle(),
                "附言：" + (note == null ? "（无）" : note));
        return R.ok(a, "已驳回");
    }

    /** 申请人撤销自己的单。 */
    @PostMapping("/{id}/cancel")
    public R<Approval> cancel(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        String note = body == null ? null : body.get("note");
        Approval a = approvalService.cancel(id, currentOperator(), note);
        audit.ok(AuditLog.ACTION_CANCEL, AuditLog.TARGET_APPROVAL, a.getApprovalNo(),
                "撤销 " + a.getApprovalNo() + "：" + a.getTitle());
        return R.ok(a, "已撤销");
    }

    /**
     * 人工提交一张审批单（不是 Agent 触发的）。
     *
     * <p>用途：有些操作人想先获批再让 Agent 做，比如"这次允许 push"。
     * 目前做成"先建单、批了再执行"，而不是"预授权通行证" ——
     * 后者要设计额度与有效期，超出本轮范围。
     */
    @PostMapping
    public R<Approval> create(@RequestBody Map<String, Object> req) {
        String type = str(req.get("requestType"), Approval.TYPE_OTHER);
        String title = str(req.get("title"), "");
        if (title.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "标题不能为空");
        }
        Approval a = approvalService.request(
                type, title, str(req.get("detail"), ""),
                str(req.get("riskLevel"), Approval.RISK_MEDIUM),
                null, Approval.REQUESTER_USER, currentOperator(),
                null, null, null, null,
                // 人工单不用幂等键（同一个标题人可能真的想提两次）
                null, null);
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_APPROVAL, a.getApprovalNo(),
                "人工提交审批单 " + a.getApprovalNo() + "：" + title,
                "风险：" + a.getRiskLevel());
        return R.ok(a, "已提交");
    }

    /** 待办数量的独立接口，给顶部徽标用。 */
    @GetMapping("/pending-count")
    public R<Integer> pendingCount() {
        return R.ok(expiryJob.pendingCount());
    }

    private String str(Object o, String def) {
        return o == null || String.valueOf(o).isBlank() ? def : String.valueOf(o).trim();
    }

    /** 从登录态取操作人。取不到就用 UNKNOWN —— 绝不接受前端自称。 */
    private String currentOperator() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof LoginUser u) {
            return u.username();
        }
        return "UNKNOWN";
    }
}
