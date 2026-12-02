package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 微信 iLink 登录凭据。对应表 hub_channel_credential。
 *
 * <p><b>{@code botToken} 等价于账号凭据</b>：拿到它就能以这个微信号的身份收发消息。
 * 所以它绝不出现在日志里、不在任何接口里明文返回。{@code toString()} 需要排除它，
 * 见下面的 {@code safeSummary()}。
 */
@Data
@TableName("hub_channel_credential")
public class ChannelCredential {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long channelId;

    /** iLink bot token。敏感，不写日志、不明文返回。 */
    private String botToken;

    /** 机器人 ID（ilink_bot_id），形如 xxx@im.bot。 */
    private String botId;

    /** 登录响应里返回的 baseurl，为空时用默认域名。 */
    private String baseUrl;

    private String ilinkUserId;

    /**
     * getupdates 的游标。
     *
     * <p><b>必须持久化</b>：它相当于"我读到哪了"。进程重启后丢了会重放一批历史消息，
     * 虽然 message_id 去重能挡住重复处理，但会话计数与"最近消息时间"会被污染。
     */
    private String updatesBuf;

    /** 已处理的最大 message_id，作为游标的第二道保险。 */
    private Long lastMsgId;

    /** ACTIVE / EXPIRED / DISABLED */
    private String status;

    private LocalDateTime lastPollAt;

    /** 最近一次错误。成功后必须清空 —— 用显式 SQL，updateById 会跳过 null。 */
    private String lastError;

    private Integer enabled;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_EXPIRED = "EXPIRED";
    public static final String STATUS_DISABLED = "DISABLED";

    /**
     * 安全的摘要，供日志与接口用。
     *
     * <p>不含 {@code botToken}。这个方法是刻意写的 —— 直接
     * {@code log.info("{}", credential)} 会因为 Lombok 的 {@code toString()}
     * 把 token 打进日志。
     */
    public String safeSummary() {
        String tokenState = botToken == null || botToken.isBlank() ? "无" : "已设置";
        return "botId=" + botId + " status=" + status + " token=" + tokenState
                + " lastPollAt=" + lastPollAt;
    }
}
