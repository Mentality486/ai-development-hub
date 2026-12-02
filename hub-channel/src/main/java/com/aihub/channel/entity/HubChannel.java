package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 通信渠道。对应表 hub_channel。
 *
 * <p>目前只有微信（经 WeClaw），但类型字段预留了 WECOM / FEISHU / HTTP ——
 * 需求要求"系统必须支持后续扩展新的通信渠道"。
 */
@Data
@TableName("hub_channel")
public class HubChannel {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String channelKey;

    /**
     * 这个微信号归哪个系统用户使用。
     *
     * <p>空 = 无主（存量数据、或多人共用的公共号）。无主的号不参与
     * "按人找号"的路由，仍靠默认渠道兜底。
     *
     * <p>为什么归属在渠道上而不是在白名单上：白名单回答"谁能跟这个机器人说话"，
     * 归属回答"这个机器人是替谁在听"。一个人可能有多个号，一个号也只属于一个人。
     */
    private Long ownerUserId;

    private String displayName;

    /** WECHAT / WECOM / FEISHU / HTTP */
    private String channelType;

    /** 网关地址。微信是 WeClaw 的本地 API 根地址（默认 http://127.0.0.1:18011）。 */
    private String gatewayUrl;

    /** 只存令牌的环境变量名，不存令牌本身 —— 与 hub_llm_provider 同一原则。 */
    private String tokenEnv;

    /** CONNECTED / DISCONNECTED / ERROR / DISABLED */
    private String status;

    /** 所有消息归到这里的默认渠道。单账号模式下就是它。 */
    private Integer isDefault;

    /**
     * 白名单外的发送者是否放行。
     *
     * <p>默认 0（拒绝）。安全默认必须是拒绝 —— 需求第 1 条就是
     * "不允许任意用户通过微信控制本地 Shell"。
     */
    private Integer allowUnknown;

    private LocalDateTime lastHeartbeatAt;

    private String lastError;

    private Integer enabled;

    /**
     * 通道实现方式：{@code NATIVE}（自研 iLink 直连）或 {@code WECLAW}（外部网关）。
     *
     * <p>两者互斥：自研模式下 {@code gatewayUrl} 根本不参与收发，
     * 页面上不该再显示"网关连不上"这种提示 —— 那会让人以为系统坏了。
     */
    private String transport;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String TRANSPORT_NATIVE = "NATIVE";
    public static final String TRANSPORT_WECLAW = "WECLAW";

    /** 兼容 Lombok 生成的 getter 命名（字段是 transport，但语义是"通道类型"）。 */
    public String getChannelTransport() {
        return transport == null || transport.isBlank() ? TRANSPORT_NATIVE : transport;
    }

    public boolean nativeTransport() {
        return TRANSPORT_NATIVE.equals(getChannelTransport());
    }

    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_DISCONNECTED = "DISCONNECTED";
    public static final String STATUS_ERROR = "ERROR";
    public static final String STATUS_DISABLED = "DISABLED";

    public static final String TYPE_WECHAT = "WECHAT";

    public boolean defaultChannel() {
        return isDefault != null && isDefault == 1;
    }

    public boolean allowUnknownSender() {
        return allowUnknown != null && allowUnknown == 1;
    }
}
