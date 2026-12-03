package com.aihub.system.conversation;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一段对话：某个会话键下的一个连续上下文。
 *
 * <p>「重新开始」= 把旧的置 CLOSED（active_key 置 NULL），再开一条新的。
 * <b>不删历史</b>：上周说过什么是有价值的记录，删掉就查不到了。
 * 同一会话键下活跃的只能有一条，靠 {@code uk_conversation_active} 保证。
 */
@Data
@TableName("hub_conversation")
public class HubConversation {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_CLOSED = "CLOSED";

    public static final String CHANNEL_WEB = "web";
    public static final String CHANNEL_WECHAT = "wechat";
    public static final String CHANNEL_OPENAI = "openai";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String sessionKey;

    /** ACTIVE 时等于 sessionKey，CLOSED 时置 NULL —— 唯一索引靠它允许"多条历史、一条活跃"。 */
    private String activeKey;

    private Long userId;

    private Long projectId;

    private String channel;

    private String title;

    private Integer messageCount;

    private String status;

    private LocalDateTime lastMessageAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
