package com.aihub.channel.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网页对话派出去的任务，记住它属于哪个对话。
 *
 * <p><b>为什么需要这张表</b>：{@code hub_task.conversation_id} 存的是
 * {@code hub_channel_session.id}（微信会话），网页对话根本没有渠道会话，
 * 所以那个字段只能是 NULL。而 {@code TaskOutcomeNotifier} 看见 NULL 就
 * 直接返回不回报 —— 于是网页里派出去的活，跑完了、结果躺在任务中心，
 * 但对话里一个字都没有。用户下一句问"盘点结果呢"，小明只能说不知道。
 *
 * <p><b>为什么放内存而不是加一列</b>：这是"这一次进程内的对话关联"，
 * 不是业务事实。加列要动 {@code TaskOutcomeEvent} 与 {@code CreateRequest}
 * 的签名（一个 record 加字段会牵动全部调用点），代价远大于收益。
 * 进程重启后关联丢失，后果只是"这次不回推"——任务结果本身在库里，
 * 任务中心照常能看，不是数据丢失。
 *
 * <p>内存泄漏风险用两条兜住：{@link #take} 拿到就删；
 * {@link #sweep} 在每次派活时顺手清掉过老的条目。
 */
@Component
public class WebTaskLink {

    /** 关联保留多久。任务本身的最长执行时间是 30 分钟，留足余量。 */
    private static final long TTL_MS = 2 * 60 * 60 * 1000L;

    /** 一条"任务 → 网页对话"的关联。公开是为了让 Notifier 能读它的字段。 */
    public record Link(Long taskId, String sessionKey, Long userId, long at) {}

    private final Map<Long, Link> links = new ConcurrentHashMap<>();

    public void bind(Long taskId, String sessionKey, Long userId) {
        if (taskId == null || sessionKey == null || sessionKey.isBlank()) {
            return;
        }
        sweep();
        links.put(taskId, new Link(taskId, sessionKey, userId, System.currentTimeMillis()));
    }

    /** 取出并删除。同一个任务只会被回报一次。 */
    public Link take(Long taskId) {
        if (taskId == null) {
            return null;
        }
        Link l = links.remove(taskId);
        return l;
    }

    /** 只查不删，排查用。 */
    public Link peek(Long taskId) {
        return taskId == null ? null : links.get(taskId);
    }

    public int size() {
        return links.size();
    }

    private void sweep() {
        long limit = System.currentTimeMillis() - TTL_MS;
        links.entrySet().removeIf(e -> e.getValue().at() < limit);
    }
}
