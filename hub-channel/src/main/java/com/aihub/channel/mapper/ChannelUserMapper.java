package com.aihub.channel.mapper;

import com.aihub.channel.entity.ChannelUser;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface ChannelUserMapper extends BaseMapper<ChannelUser> {

    @Select("SELECT * FROM hub_channel_user WHERE channel_id = #{channelId} ORDER BY id")
    List<ChannelUser> selectByChannel(@Param("channelId") Long channelId);

    /**
     * 按外部用户 ID 查白名单记录。
     *
     * <p>查出来之后调用方还要判 {@code allowed}：能查到不等于放行 ——
     * 白名单里的人也可能被临时停用，这与"不在白名单"是两种不同的拒绝原因，
     * 提示语应该不同。
     */
    @Select("SELECT * FROM hub_channel_user WHERE channel_id = #{channelId} "
            + "AND external_user_id = #{externalUserId}")
    ChannelUser selectByExternalId(@Param("channelId") Long channelId,
                                   @Param("externalUserId") String externalUserId);

    /** 第一个允许的用户，用于 HTTP 模式拿不到发送者 ID 时按默认身份处理。 */
    @Select("SELECT * FROM hub_channel_user WHERE channel_id = #{channelId} AND allowed = 1 "
            + "ORDER BY id LIMIT 1")
    ChannelUser selectFirstAllowed(@Param("channelId") Long channelId);

    /**
     * 最近还在说话的允许用户。HTTP 模式拿不到发送者 ID 时用它代替
     * {@link #selectFirstAllowed}。
     *
     * <p><b>为什么不能用"第一个"</b>：白名单是按 id 升序存的，第一个往往是最早
     * 那次调试留下的记录。实测事故：旧机器人时代留下的
     * {@code wangchong@im.wechat} 一直排在第一位，重新扫码换了机器人之后这个
     * 用户标识在新机器人下已经不存在，于是每次回推都被微信拒
     * （{@code ret=-3 invalid arguments}），而任务本身执行成功 ——
     * 用户只看到"没收到结果"，日志里也只有一句 invalid arguments。
     *
     * <p>换成"最近活跃"之后，选中的是真正刚跟机器人说过话的那个人，
     * 也就是唯一合理的默认身份。
     *
     * <p>并列时按会话 id 倒序：后建的会话属于当前的机器人，旧的属于上一台。
     */
    @Select("SELECT u.* FROM hub_channel_user u "
            + "JOIN hub_channel_session s ON s.channel_id = u.channel_id "
            + "  AND s.external_user_id = u.external_user_id "
            + "WHERE u.channel_id = #{channelId} AND u.allowed = 1 "
            + "ORDER BY s.last_message_at DESC, s.id DESC LIMIT 1")
    ChannelUser selectMostRecentAllowed(@Param("channelId") Long channelId);

    /**
     * 把一条微信白名单记录绑到系统账号上（传 null 即解绑）。
     *
     * <p>显式 SQL 而不是 {@code updateById}：解绑要把 {@code user_id} 写回 NULL，
     * 而 MyBatis-Plus 默认跳过 null 字段，UPDATE 语句里根本不会出现这一列，
     * 于是"点了解绑但没生效"。
     */
    @Update("UPDATE hub_channel_user SET user_id = #{userId}, updated_at = NOW(3) WHERE id = #{id}")
    int bindUser(@Param("id") Long id, @Param("userId") Long userId);

    /** 某个系统账号绑定的那条微信。一个人的微信只有一条（唯一索引保证）。 */
    @Select("SELECT * FROM hub_channel_user WHERE user_id = #{userId} ORDER BY id LIMIT 1")
    ChannelUser selectByUserId(@Param("userId") Long userId);

    /**
     * 把某个系统账号从所有微信上解绑。
     *
     * <p>管理员删除用户时必须调它：{@code hub_channel_user.user_id} 没有外键
     * （刻意不加，见 V19 注释），用户删了但这里还指着那个 id，就会留下一行
     * 指向不存在账号的白名单记录，而且那条微信以后还会认着"某人"的 AI 总管。
     */
    @Update("UPDATE hub_channel_user SET user_id = NULL, updated_at = NOW(3) WHERE user_id = #{userId}")
    int unbindUser(@Param("userId") Long userId);
}
