package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.ApprovalDesk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link ApprovalDesk} 的实现：把审批单状态暴露给需要等它的人（当前是 hub-task）。
 *
 * <p>为什么不直接让调用方注入 ApprovalMapper：那需要 hub-task 依赖 hub-approval，
 * 而 hub-approval 已经依赖 hub-agent（拿 PermissionApprover 的契约），
 * 两条依赖一交叉就成环。窄接口放 hub-common 是为了让依赖图保持单向。
 */
@Component
public class ApprovalDeskImpl implements ApprovalDesk {

    private static final Logger log = LoggerFactory.getLogger(ApprovalDeskImpl.class);

    private final ApprovalMapper approvalMapper;

    public ApprovalDeskImpl(ApprovalMapper approvalMapper) {
        this.approvalMapper = approvalMapper;
    }

    @Override
    public String statusOf(String approvalNo) {
        if (approvalNo == null || approvalNo.isBlank()) {
            return null;
        }
        try {
            Approval a = approvalMapper.selectByNo(approvalNo);
            return a == null ? null : a.getStatus();
        } catch (RuntimeException e) {
            // 查库失败不等于"已批复"。返回 null 让调用方继续等，下一轮还会再查 ——
            // 这里若抛出去，一次数据库抖动就会把还在等的任务判死。
            log.warn("查审批单 {} 状态失败，本轮按未决处理：{}", approvalNo, e.getMessage());
            return null;
        }
    }
}
