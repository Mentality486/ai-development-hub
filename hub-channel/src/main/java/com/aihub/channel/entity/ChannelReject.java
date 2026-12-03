package com.aihub.channel.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 被白名单拒绝的一次来信。对应表 hub_channel_reject。
 *
 * <p>存在的唯一理由：让管理员能拿到"发消息那人的微信标识"。
 *
 * <p>为什么要单独一张表 —— 白名单拒绝发生在建会话<b>之前</b>，被拒的消息
 * 不会进 {@code hub_message}（那表要 session_id，而被拒的没有会话）。于是
 * 用户被拒时，除了他手机上那条提示，系统里没有任何地方记着他的标识，
 * 管理员想加他进白名单也无从下手。实测就卡在这里。
 */
@Data
@TableName("hub_channel_reject")
public class ChannelReject {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long channelId;

    /** 发消息那人的真实标识，形如 {@code o9cq80xxxxxx@im.wechat}。 */
    private String externalUserId;

    /** 最近一次被拒消息的内容（截断），用于辨认"是不是我要找的那个人"。 */
    private String content;

    /** 拒绝原因，直接给管理员看。 */
    private String reason;

    /** 同一人被拒的总次数。连发五条不该刷出五行。 */
    private Integer hitCount;

    private LocalDateTime firstAt;

    private LocalDateTime lastAt;
}
