package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 渠道消息。对应表 hub_message。
 *
 * <p>{@code direction} 是必需的：没有它就分不清"用户说的"和"小明说的"，
 * 回放对话时顺序与归属都会乱。
 *
 * <p>{@code externalMsgId} 用于去重。WeClaw 的 README 明确写了语音消息会重复推送
 * （"Duplicate voice events are de-duplicated"），服务端必须自己也能挡 ——
 * 依赖上游去重等于把幂等性寄托在别人身上。
 */
@Data
@TableName("hub_message")
public class HubMessage {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long sessionId;

    /** IN = 用户发来的，OUT = 小明回出去的。 */
    private String direction;

    private String externalMsgId;

    /** TEXT / IMAGE / FILE / VOICE / SYSTEM */
    private String contentType;

    private String content;

    /** 正文是否被截断（长文完整内容在 agent_run.output 里）。 */
    private Integer truncated;

    /** SENT / FAILED / QUEUED —— WeClaw 返回 queued 表示进了待发箱。 */
    private String sendStatus;

    private String sendError;

    /**
     * 走的是哪条通道：{@code WECLAW} 或 {@code NATIVE}（自研 iLink）。
     *
     * <p>排障时这个字段很关键 —— 两条链路的失败原因完全不同
     * （一条是外部网关，一条是我们自己的协议实现）。
     */
    private String transport;

    private LocalDateTime createdAt;

    public static final String DIR_IN = "IN";
    public static final String DIR_OUT = "OUT";

    public static final String TYPE_TEXT = "TEXT";
    public static final String TYPE_SYSTEM = "SYSTEM";

    public static final String SEND_SENT = "SENT";
    public static final String SEND_FAILED = "FAILED";
    public static final String SEND_QUEUED = "QUEUED";

    /**
     * 按设计没有主动推送，不是失败。
     *
     * <p>典型场景：WeClaw 的 HTTP 模式不携带发送者标识（identity_source=INFERRED），
     * 我们没法主动回推，回复内容会随本次 HTTP 响应返回给网关。
     *
     * <p>这个状态是后来补的。在这之前这种消息被写成 FAILED + "未尝试发送"，
     * 页面上和真正的发送失败一样标红 —— 用户看到 24 条红色会去查通道，
     * 而通道是好的，"查不出问题"比"有问题"更耗人。
     */
    public static final String SEND_SKIPPED = "SKIPPED";

    /** 正文上限。超长截断，避免单行消息把表撑爆（需求要求大文本独立存储）。 */
    public static final int MAX_CONTENT = 8000;
}
