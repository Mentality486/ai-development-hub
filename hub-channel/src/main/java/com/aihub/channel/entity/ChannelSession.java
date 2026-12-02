package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 渠道会话。对应表 hub_channel_session。
 *
 * <p>需求要求"不能把所有微信用户的对话放在同一个上下文中"。这张表是隔离的落点：
 * {@code sessionKey} 由渠道与外部用户 ID 派生，稳定可复现，同一个用户下次来
 * 还能接上同一段上下文。
 *
 * <p>{@code identitySource} 记录身份是怎么来的，这是本项目的诚实性要求：
 * <ul>
 *   <li>{@code IDENTIFIED} —— 真拿到了微信用户标识</li>
 *   <li>{@code INFERRED} —— WeClaw 的 HTTP 模式不带发送者 ID，只能按默认用户推断</li>
 * </ul>
 * 区分这两者是必要的：INFERRED 意味着"如果有第二个人用这个号，上下文会串"，
 * 这一点必须能在页面上看到，而不是悄悄发生。
 */
@Data
@TableName("hub_channel_session")
public class ChannelSession {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long channelId;

    /** 会话唯一键，如 sha1(channelKey + ':' + externalUserId)。 */
    private String sessionKey;

    private String externalUserId;

    private Long userId;

    /** ACTIVE / IDLE / CLOSED */
    private String status;

    private String title;

    private Integer messageCount;

    private LocalDateTime lastMessageAt;

    /** IDENTIFIED / INFERRED */
    private String identitySource;

    /**
     * 最近一条消息的 {@code context_token}。
     *
     * <p>微信判定"能不能给你发"的依据，回消息时必须原样带回。缺失会导致发送被拒 ——
     * 这就是所谓"24 小时推送窗口"的机制来源。
     */
    private String contextToken;

    /**
     * 回消息时的 {@code to_user_id}。
     *
     * <p>与 {@link #externalUserId} 不是一回事：那个是"谁发来的"，这个是"发给谁"。
     * 微信 sendmessage 的方向语义是 from=自己 to=对方，所以这里存机器人自己的 ID。
     */
    private String replyTo;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String SOURCE_IDENTIFIED = "IDENTIFIED";
    public static final String SOURCE_INFERRED = "INFERRED";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_CLOSED = "CLOSED";
}
