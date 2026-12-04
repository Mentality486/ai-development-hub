package com.aihub.common;

/**
 * 审批单状态的只读查询口。
 *
 * <p>为什么放在 hub-common：查审批单的是 hub-task（要靠它把挂起的任务唤回），
 * 而审批单住在 hub-approval。hub-task 不依赖 hub-approval，也不能反过来让
 * hub-approval 依赖 hub-task —— 两头都成环。所以接口放中间这层，
 * 实现留在 hub-approval，运行时由 Spring 按类型接上。
 *
 * <p>只提供读：写审批单必须走 ApprovalService，那里有乐观锁和状态校验。
 */
public interface ApprovalDesk {

    /**
     * 按单号查状态。
     *
     * @return {@code PENDING} / {@code APPROVED} / {@code REJECTED} / {@code EXPIRED} / {@code CANCELLED}；
     *         单号查不到（含从未存在、被清理）返回 {@code null}
     */
    String statusOf(String approvalNo);

    /** 没有任何实现时的兜底：一律返回 null。调用方必须把 null 当成"查不到，继续等"。 */
    ApprovalDesk NONE = approvalNo -> null;
}
