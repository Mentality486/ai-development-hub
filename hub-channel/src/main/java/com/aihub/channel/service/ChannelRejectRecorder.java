package com.aihub.channel.service;

import com.aihub.channel.mapper.ChannelRejectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 把"被白名单拒掉的消息"记下来，好让管理员能拿到发送者标识。
 *
 * <p><b>为什么必须单独成 bean 且用 {@code REQUIRES_NEW}</b>：
 * 调用点在 {@link WeChatInboundService#handleWithNative} 的 {@code catch} 分支里，
 * 那时外层事务已经被 Spring 标成 rollback-only（白名单拒绝抛的是
 * {@code BusinessException}，穿过内层 {@code @Transactional} 代理边界时就被标了）。
 * 在那个事务里写任何东西，提交时都会一起回滚 —— 记录写不进去。
 *
 * <p>{@code REQUIRES_NEW} 会挂起外层事务、另开一个物理事务，提交不受外层影响。
 * 而 {@code @Transactional} 是代理触发的，所以这个方法不能写在
 * {@code WeChatInboundService} 自己的类里自调用（自调用不走代理，
 * 传播设置完全不生效 —— 这个坑在写 {@code TaskIdempotencyLookup} 时也踩过）。
 *
 * <p>落地失败的后果是静默的：管理员回到那个"不知道自己标识"的死局，
 * 所以这里<b>吞掉异常只记 warn</b>，不让它把"回用户一句话"这件事也搞挂。
 */
@Service
public class ChannelRejectRecorder {

    private static final Logger log = LoggerFactory.getLogger(ChannelRejectRecorder.class);

    /** 内容截断长度，与表的 content 列宽一致。 */
    private static final int CONTENT_MAX = 500;

    private final ChannelRejectMapper rejectMapper;

    public ChannelRejectRecorder(ChannelRejectMapper rejectMapper) {
        this.rejectMapper = rejectMapper;
    }

    /**
     * 记一次被拒。失败只 warn，不抛。
     *
     * @param channelId        渠道 ID
     * @param externalUserId   发消息那人的标识（这张表存在的全部意义，为空则不记）
     * @param content          消息内容，会截断
     * @param reason           拒绝原因，直接给人看
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Long channelId, String externalUserId, String content, String reason) {
        if (channelId == null || externalUserId == null || externalUserId.isBlank()) {
            // 没有标识就没有记录的价值 —— 这张表存在的唯一目的就是留住标识
            return;
        }
        try {
            rejectMapper.upsert(channelId, externalUserId.trim(),
                    truncate(content), truncate(reason));
            log.info("已记录被拒消息：渠道={} 发送者={}", channelId, externalUserId.trim());
        } catch (RuntimeException e) {
            // 记不下来不影响"告诉对方他被拒了"这件事
            log.warn("记录被拒消息失败（不影响拒绝本身）：{}", e.getMessage());
        }
    }

    /** 该渠道最近被拒的几条，管理页面展示。 */
    public java.util.List<com.aihub.channel.entity.ChannelReject> recent(Long channelId, int limit) {
        if (channelId == null) {
            return java.util.List.of();
        }
        try {
            return rejectMapper.selectRecent(channelId, Math.max(1, Math.min(limit, 100)));
        } catch (RuntimeException e) {
            log.warn("查询被拒消息失败：{}", e.getMessage());
            return java.util.List.of();
        }
    }

    /** 这人已经加进白名单了，把记录清掉。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int forget(Long channelId, String externalUserId) {
        if (channelId == null || externalUserId == null || externalUserId.isBlank()) {
            return 0;
        }
        try {
            return rejectMapper.deleteByUser(channelId, externalUserId.trim());
        } catch (RuntimeException e) {
            log.warn("清掉被拒记录失败：{}", e.getMessage());
            return 0;
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int clear(Long channelId) {
        if (channelId == null) {
            return 0;
        }
        try {
            return rejectMapper.clearChannel(channelId);
        } catch (RuntimeException e) {
            log.warn("清空被拒记录失败：{}", e.getMessage());
            return 0;
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        String t = s.strip();
        return t.length() <= CONTENT_MAX ? t : t.substring(0, CONTENT_MAX) + "…";
    }
}
