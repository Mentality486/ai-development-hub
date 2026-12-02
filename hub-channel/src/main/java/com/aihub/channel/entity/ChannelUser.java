package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 渠道用户白名单。对应表 hub_channel_user。
 *
 * <p>需求安全第 1、2 条：不允许任意用户通过微信控制本地 Shell，必须建立白名单。
 * 这张表就是那道门。
 *
 * <p>{@code externalUserId} 是微信侧的标识（形如 {@code xxx@im.wechat}），
 * {@code userId} 是它绑定的系统用户 —— 两者分开存，因为需求模块一明确要求
 * "不能把微信账号直接当成 AI 员工身份"，同理微信账号也不等于系统用户。
 */
@Data
@TableName("hub_channel_user")
public class ChannelUser {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long channelId;

    /** 微信侧用户标识，如 wxid_xxx@im.wechat。 */
    private String externalUserId;

    /** 备注名，便于人识别是谁。 */
    private String displayName;

    /** 绑定的系统用户，可为空（只登记不绑账号）。 */
    private Long userId;

    /** 单独开关：白名单里的人也可能被临时停用，不必删行。 */
    private Integer allowed;

    private String note;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /**
     * 是否放行。
     *
     * <p><b>方法名不能叫 {@code isAllowed()}</b>：Lombok 会为 {@code allowed} 字段生成
     * {@code getAllowed()}，再出现一个 {@code isAllowed()} 就成了同一个属性两个
     * getter，且返回类型不同（Integer vs boolean）。MyBatis 反射时直接报
     * {@code Illegal overloaded getter method with ambiguous type for property 'allowed'}，
     * 插入白名单会 500。这个坑实测踩过一次。
     */
    public boolean allowedFlag() {
        return allowed != null && allowed == 1;
    }
}
