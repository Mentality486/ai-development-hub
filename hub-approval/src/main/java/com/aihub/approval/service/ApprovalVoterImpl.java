package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.ApprovalVoter;
import com.aihub.common.AuditSink;
import com.aihub.common.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * {@link ApprovalVoter} 的实现：把"看一张单 / 批一张单"暴露给微信入口。
 *
 * <p><b>为什么不直接让 hub-channel 注入 ApprovalService</b>：
 * 依赖方向会变成 channel → approval，而 approval 已经依赖 agent，
 * agent 又被 channel 依赖 —— 三条边凑在一起，将来 approval 想复用
 * 通知能力就成环。更重要的是权限模型不同：网页侧走 Spring Security 的
 * {@code approval:decide}，微信侧走"账号绑定 + 团队长"，两种判定混在
 * 一个类里，改一边会不知不觉动到另一边。
 *
 * <p><b>这里不判权限</b>：调用方（{@code ChannelApprovalService}）已经判过。
 * 本类只负责"把决定写下去并把失败原因翻译成人话"。
 *
 * <p><b>为什么不在这里唤醒任务</b>：{@code TaskDispatcher.sweepApprovals}
 * 每 10 秒扫一遍等待审批的任务。让审批模块反过来调调度器是反向依赖
 * （approval 不认识 task）。10 秒的延迟对"人工点一下"这个场景完全够。
 */
@Component
public class ApprovalVoterImpl implements ApprovalVoter {

    private static final Logger log = LoggerFactory.getLogger(ApprovalVoterImpl.class);

    private final ApprovalMapper approvalMapper;
    private final ApprovalService approvalService;

    /**
     * 审计口，可空。
     *
     * <p>微信里批准一个危险动作，和网页里点批准是同一件事，留痕不能少一条 ——
     * 事后追查时"谁批的、从哪批的"必须都在库里。没有实现时退化成只打日志。
     */
    private final ObjectProvider<AuditSink> auditProvider;

    public ApprovalVoterImpl(ApprovalMapper approvalMapper, ApprovalService approvalService,
                             ObjectProvider<AuditSink> auditProvider) {
        this.approvalMapper = approvalMapper;
        this.approvalService = approvalService;
        this.auditProvider = auditProvider;
    }

    @Override
    public Snapshot view(String approvalNo) {
        if (approvalNo == null || approvalNo.isBlank()) {
            return null;
        }
        Approval a;
        try {
            a = approvalMapper.selectByNo(approvalNo.trim());
        } catch (RuntimeException e) {
            // 查库失败按"查不到"处理：调用方会回一句"没有这个单号"，
            // 比抛出去让整条微信消息处理链路炸掉好。
            log.warn("查审批单 {} 失败：{}", approvalNo, e.getMessage());
            return null;
        }
        if (a == null) {
            return null;
        }
        return snapshot(a);
    }

    @Override
    public java.util.List<Snapshot> pending(int limit) {
        int n = limit <= 0 ? 5 : Math.min(limit, 20);
        try {
            // 走 selectPending 而不是 selectRecent：微信里要看的是"还能批的"，
            // 已经批过/过期/驳回的单子复述一遍只会让人以为还有事要办。
            return approvalMapper.selectPending().stream()
                    .limit(n)
                    .map(this::snapshot)
                    .toList();
        } catch (RuntimeException e) {
            log.warn("查待审批单失败：{}", e.getMessage());
            return java.util.List.of();
        }
    }

    private Snapshot snapshot(Approval a) {
        return new Snapshot(a.getApprovalNo(), a.getTitle(), a.getRequestType(),
                a.getRiskLevel(), a.getTaskNo(), a.getStatus(), a.getRequester(),
                a.getMatchedRule());
    }

    @Override
    public String decide(String approvalNo, boolean approve, String operator, String note) {
        if (approvalNo == null || approvalNo.isBlank()) {
            return "没说要批哪张单。格式：/approve APR-10001";
        }
        Approval a;
        try {
            a = approvalMapper.selectByNo(approvalNo.trim());
        } catch (RuntimeException e) {
            log.warn("查审批单 {} 失败：{}", approvalNo, e.getMessage());
            return "查审批单 " + approvalNo + " 时出错了，请稍后再试。";
        }
        if (a == null) {
            return "没有 " + approvalNo + " 这张审批单。发 /approvals 看待处理的单号。";
        }

        try {
            Approval done = approve
                    ? approvalService.approve(a.getId(), operator, note)
                    : approvalService.reject(a.getId(), operator, note);
            audit(done, approve, operator, note);
            log.info("审批单 {} 从微信被{}（操作人 {}）",
                    done.getApprovalNo(), approve ? "批准" : "驳回", operator);
            return null;
        } catch (BusinessException e) {
            // 已处理过 / 已过期 / 并发被人抢先 —— 这些 message 本来就是给人看的，
            // 原样复述比重新拼一句"操作失败"有用得多：人要据此决定下一步做什么。
            return e.getMessage();
        } catch (RuntimeException e) {
            log.warn("审批单 {} 处理失败：{}", approvalNo, e.getMessage());
            return "处理 " + approvalNo + " 时出错了：" + e.getMessage();
        }
    }

    /**
     * 留痕。
     *
     * <p>detail 里必须写"来自微信"：网页与微信都能批同一张单，
     * 事后只看 {@code decided_by} 分不出是哪条路进来的，
     * 而这两条路的风险不同（手机丢了也能批）。
     */
    private void audit(Approval a, boolean approve, String operator, String note) {
        try {
            AuditSink sink = auditProvider == null ? null : auditProvider.getIfAvailable();
            if (sink == null) {
                return;
            }
            sink.ok(approve ? AuditSink.ACTION_EXECUTE : AuditSink.ACTION_UPDATE,
                    "APPROVAL", a.getApprovalNo(),
                    (approve ? "批准 " : "驳回 ") + a.getApprovalNo() + "：" + a.getTitle(),
                    "来自微信；操作人 " + operator + "；附言：" + (note == null ? "（无）" : note));
        } catch (RuntimeException e) {
            // 审计失败不能把已经生效的审批回滚掉 —— 决定已经写进库了
            log.warn("审批单 {} 的审计没写进去：{}", a.getApprovalNo(), e.getMessage());
        }
    }
}
