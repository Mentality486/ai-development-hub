package com.aihub.common;

/**
 * 作废挂在某个任务上的待审批单。
 *
 * <p><b>为什么必须有这个口子</b>：任务进了终态（SUCCESS / FAILED / CANCELLED）之后，
 * 它此前挂起的审批单不会自己消失 —— 实测 TASK-10112 已经 SUCCESS 了，
 * 库里还留着 6 张 PENDING 单。后果不是"多几行脏数据"，而是点「批准」之后
 * 什么也不会发生：{@code TaskDispatcher.onApprovalDecided} 按单号找不到还能被唤醒的任务，
 * 直接 return；而 ApprovalService 已经把这张单标成 APPROVED。于是界面显示"已批准"、
 * 任务毫无变化，人只会以为系统坏了。
 *
 * <p><b>为什么放 hub-common 而不是直接让 hub-task 依赖 hub-approval</b>：
 * hub-approval 已经依赖 hub-agent，hub-task 再反向依赖它就成了环。
 * 与 {@link ApprovalDesk} 一样的处理：窄接口放中间层，实现留在 hub-approval。
 *
 * <p>与 {@link ApprovalDesk} 分开是因为一个是读一个是写。读可以由调用方随便查，
 * 写作废必须带原因、必须留流水，所以是两个接口而不是一个多方法接口。
 */
public interface ApprovalCloser {

    /**
     * 把挂在这个任务上的待审批单全部作废。
     *
     * @param taskId 任务主键
     * @param reason 写进审批流水的作废原因，例："任务已成功，无需再批"
     * @return 作废的张数
     */
    int cancelPendingForTask(Long taskId, String reason);

    /** 没有实现时的兜底：什么都不做。审批单留在那儿比抛异常好 —— 后者会让任务收尾失败。 */
    ApprovalCloser NONE = (taskId, reason) -> 0;
}
