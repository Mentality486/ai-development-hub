package com.aihub.common;

/**
 * 新建了一张审批单，需要通知到人。
 *
 * <p><b>为什么用事件而不是让 ApprovalService 直接发微信</b>：方向不能反。
 * 审批在 {@code hub-approval} 里，发送微信在 {@code hub-channel} 里，
 * 而 channel 已经依赖 task / agent 一大串，让 approval 再去依赖 channel 就成了环。
 * 事件把"有这么一张单"广播出去，谁关心谁听 —— 将来要加邮件、加桌面通知，
 * 都只是多一个监听者，审批本身一行都不用改。
 *
 * <p><b>为什么带 taskId 而不是直接带会话 id</b>：单子建出来的时候，
 * 建单这一层只认得出任务；"这个任务是从哪个微信会话发起的"是渠道侧的账
 * （{@code hub_task.conversation_id}），让监听者自己去查，比在这里多依赖一张表更省。
 *
 * <p><b>为什么不带命令原文</b>：微信消息里塞一整条 shell 命令只会让人看不清重点。
 * 监听者要详情应该去审批页看，消息只需要说清"哪个任务卡在等谁点头"。
 *
 * @param approvalId   审批单主键
 * @param approvalNo   对外单号，如 APR-10021
 * @param title        单子标题（已经过长度截断）
 * @param riskLevel    LOW / MEDIUM / HIGH / CRITICAL
 * @param taskId       关联任务主键，可能为 null（人工在审批页手工建的单）
 * @param taskNo       关联任务号，可能为 null
 */
public record ApprovalRequestedEvent(Long approvalId,
                                     String approvalNo,
                                     String title,
                                     String riskLevel,
                                     Long taskId,
                                     String taskNo) {
}
