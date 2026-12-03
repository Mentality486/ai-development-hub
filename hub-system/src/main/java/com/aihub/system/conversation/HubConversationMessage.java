package com.aihub.system.conversation;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条对话消息。
 *
 * <p><b>只存说的内容，不存 system 提示词</b>：提示词每次由身份 + 项目 + 记忆现拼，
 * 存下来只会立刻过期 —— 用户改完性格后，历史里那条旧提示词还在，模型会看到两份矛盾的自己。
 *
 * <p><b>图片只记数量，不存图</b>：一张图 base64 几十万字符，存进历史后每轮都要重发，
 * token 成本立刻失控；模型也只需要在当轮看到那张图。
 */
@Data
@TableName("hub_conversation_message")
public class HubConversationMessage {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long conversationId;

    private String role;

    private String content;

    private Integer imageCount;

    /** 仅 assistant 行有意义：这轮实际用了多少输入 token。 */
    private Integer promptTokens;

    private Integer completionTokens;

    private LocalDateTime createdAt;
}
