package com.aihub.task.event;

/**
 * 任务走到终态时发出的领域事件。
 *
 * <p><b>为什么用事件而不是让 TaskDispatcher 直接回调渠道</b>：依赖方向不能反。
 * {@code hub-channel} 已经依赖 {@code hub-task}（渠道要建任务），如果 task 反过来
 * 依赖 channel 就成了环。事件把"任务结束了"这个事实广播出去，谁关心谁来听，
 * task 侧不需要知道监听者是谁 —— 将来要在 Windows 弹通知、发邮件，都只是多一个监听者。
 *
 * <p><b>为什么带 conversationId 而不是整个会话对象</b>：事件在 dispatcher 的工作线程里
 * 发出，监听者可能异步执行。只传 id，让监听者自己去查最新状态，避免拿着一个
 * 已经过期的对象做判断。
 *
 * @param taskId       任务主键
 * @param taskNo       对外任务号，如 TASK-10009
 * @param title        任务标题
 * @param status       终态：SUCCESS / FAILED / CANCELLED
 * @param summary      成功时的验收报告（编译、测试、改动统计），失败时为 null
 * @param error        失败原因，成功时为 null
 * @param conversationId 发起这次任务的渠道会话 id（{@code hub_channel_session.id}）。
 *                       null 表示任务不是从渠道发起的（例如 Web 端建的），监听者应忽略。
 * @param agentName    主执行 Agent 的显示名，用于回报文案
 */
public record TaskOutcomeEvent(Long taskId,
                               String taskNo,
                               String title,
                               String status,
                               String summary,
                               String error,
                               Long conversationId,
                               String agentName) {

    /** 是否是从某个渠道会话发起、需要回报给用户的任务。 */
    public boolean hasConversation() {
        return conversationId != null;
    }
}
