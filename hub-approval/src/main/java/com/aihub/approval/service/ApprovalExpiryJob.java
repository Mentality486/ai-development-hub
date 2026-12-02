package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 审批超时清理。
 *
 * <p><b>为什么必须有</b>：挂起的执行会一直占着 Agent 会话。不设超时，
 * 一个没人管的审批单就能把执行队列堵死 —— 后面所有任务都排队等它。
 *
 * <p>所以每张单都有 {@code expireAt}，到点由这里批量置为 EXPIRED。
 * 顺便也保证了"审批单不会永远挂在待办里让人无从下手"。
 */
@Component
public class ApprovalExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(ApprovalExpiryJob.class);

    private final ApprovalService approvalService;
    private final ApprovalMapper approvalMapper;

    public ApprovalExpiryJob(ApprovalService approvalService, ApprovalMapper approvalMapper) {
        this.approvalService = approvalService;
        this.approvalMapper = approvalMapper;
    }

    /**
     * 每分钟扫一次。
     *
     * <p>用 {@code fixedDelay} 而不是 {@code fixedRate}：前者保证上次跑完才排下次，
     * 后者在数据库慢的时候会堆积任务。清理本身不紧急，晚几秒没关系。
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void expireOverdue() {
        try {
            int n = approvalService.expireOverdue();
            if (n > 0) {
                log.info("审批超时清理：{} 张单已过期", n);
            }
        } catch (RuntimeException e) {
            // 定时任务抛异常会静默死掉，之后再也不跑 —— 必须自己接住
            log.warn("审批超时清理失败（下轮重试）：{}", e.getMessage());
        }
    }

    /** 供页面显示"还有几张待办"用。 */
    public int pendingCount() {
        try {
            return approvalMapper.countPending();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 待办里风险最高的一张，用于微信提醒里点出重点。 */
    public Approval mostUrgentPending() {
        var list = approvalMapper.selectPending();
        if (list.isEmpty()) {
            return null;
        }
        // PENDING 单按创建时间倒序，这里挑风险最高的那张
        return list.stream()
                .min(java.util.Comparator.comparingInt(a -> riskWeight(a.getRiskLevel())))
                .orElse(list.get(0));
    }

    private static int riskWeight(String level) {
        return switch (level == null ? "" : level) {
            case Approval.RISK_CRITICAL -> 0;
            case Approval.RISK_HIGH -> 1;
            case Approval.RISK_MEDIUM -> 2;
            default -> 3;
        };
    }
}
