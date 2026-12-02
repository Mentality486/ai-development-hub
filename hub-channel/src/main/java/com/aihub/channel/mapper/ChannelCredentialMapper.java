package com.aihub.channel.mapper;

import com.aihub.channel.entity.ChannelCredential;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface ChannelCredentialMapper extends BaseMapper<ChannelCredential> {

    /**
     * 取启用的凭据。<b>按 id 倒序</b> —— 轮询器只取第一条，必须是最新登录的那个。
     *
     * <p>曾经用正序，导致重新扫码换了机器人之后，轮询器还在问旧机器人：
     * 用户发的消息进了新机器人，系统却一直在旧机器人那边等，表现就是"发什么都没反应"。
     */
    @Select("SELECT * FROM hub_channel_credential WHERE enabled = 1 ORDER BY id DESC")
    List<ChannelCredential> selectEnabled();

    /**
     * 登录成功后把同一渠道的其它凭据停用。
     *
     * <p>一个渠道同一时刻只能有一个有效机器人 —— 微信那边的绑定关系也是唯一的，
     * 留两条 enabled 只会让轮询器随机问其中一个。
     */
    @Update("UPDATE hub_channel_credential SET enabled = 0, status = 'REPLACED', "
            + "last_error = '已用新的扫码登录替换', updated_at = NOW(3) "
            + "WHERE channel_id = #{channelId} AND id <> #{keepId} AND enabled = 1")
    int disableOthers(@Param("channelId") Long channelId, @Param("keepId") Long keepId);

    @Select("SELECT * FROM hub_channel_credential WHERE channel_id = #{channelId} "
            + "AND enabled = 1 ORDER BY id LIMIT 1")
    ChannelCredential selectByChannel(@Param("channelId") Long channelId);

    @Select("SELECT * FROM hub_channel_credential WHERE bot_id = #{botId}")
    ChannelCredential selectByBotId(@Param("botId") String botId);

    /**
     * 写轮询进度。
     *
     * <p>把游标、最大消息 ID、最近拉取时间一起写，用显式 SQL 而不是 updateById：
     * 后者跳过 null 字段，而"清空 last_error"恰恰需要写 null。
     */
    @Update("UPDATE hub_channel_credential SET updates_buf = #{buf}, last_msg_id = #{lastMsgId}, "
            + "last_poll_at = NOW(3), last_error = NULL, status = 'ACTIVE', updated_at = NOW(3) "
            + "WHERE id = #{id}")
    int updatePollProgress(@Param("id") Long id,
                           @Param("buf") String buf,
                           @Param("lastMsgId") Long lastMsgId);

    /** 只写错误与状态。成功后由 {@link #updatePollProgress} 清掉。 */
    @Update("UPDATE hub_channel_credential SET status = #{status}, last_error = #{error}, "
            + "updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id,
                     @Param("status") String status,
                     @Param("error") String error);

    /** 凭据失效（token 过期/被踢）时置为 EXPIRED，轮询循环会跳过它。 */
    @Update("UPDATE hub_channel_credential SET enabled = 0, status = 'EXPIRED', "
            + "last_error = #{error}, updated_at = NOW(3) WHERE id = #{id}")
    int markExpired(@Param("id") Long id, @Param("error") String error);
}
