package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.entity.ApprovalAction;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.ApprovalCloser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * {@link ApprovalCloser} 的实现：任务进终态时把挂在它身上的待审批单作废。
 *
 * <p>作废而不是删除。删掉的话，事后再看这个任务，会有一条"当时停下来等过审批"
 * 的日志却找不到那张单，谁也不知道当时在等什么。置成 CANCELLED 并带一句原因，
 * 追溯链才是完整的。
 */
@Component
public class ApprovalCloserImpl implements ApprovalCloser {

    private static final Logger log = LoggerFactory.getLogger(ApprovalCloserImpl.class);

    private final ApprovalMapper approvalMapper;
    private final ApprovalService approvalService;

    public ApprovalCloserImpl(ApprovalMapper approvalMapper, ApprovalService approvalService) {
        this.approvalMapper = approvalMapper;
        this.approvalService = approvalService;
    }

    @Override
    public int cancelPendingForTask(Long taskId, String reason) {
        if (taskId == null) {
            return 0;
        }
        List<Approval> pending;
        try {
            pending = approvalMapper.selectByTask(taskId);
        } catch (RuntimeException e) {
            log.warn("查任务 {} 的审批单失败，跳过作废：{}", taskId, e.getMessage());
            return 0;
        }
        int closed = 0;
        for (Approval a : pending) {
            if (!a.pending()) {
                continue;
            }
            try {
                approvalService.cancel(a.getId(), ApprovalAction.OPERATOR_SYSTEM,
                        reason == null ? "任务已结束，这张单不用再批了" : reason);
                closed++;
            } catch (RuntimeException e) {
                // 单条失败不影响其它单：可能刚好被人同时点掉了（乐观锁返回 0 行会抛业务异常），
                // 那种情况下它已经有了结论，本来也不该被我们改写。
                log.debug("审批单 {} 作废未生效（可能已被处理）：{}", a.getApprovalNo(), e.getMessage());
            }
        }
        if (closed > 0) {
            log.info("任务 {} 已结束，作废 {} 张待审批单", taskId, closed);
        }
        return closed;
    }
}
