package com.aihub.channel.mapper;

import com.aihub.channel.entity.ChannelSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface ChannelSessionMapper extends BaseMapper<ChannelSession> {

    @Select("SELECT * FROM hub_channel_session WHERE session_key = #{key}")
    ChannelSession selectByKey(@Param("key") String key);

    @Select("SELECT * FROM hub_channel_session WHERE channel_id = #{channelId} "
            + "ORDER BY last_message_at DESC, id DESC")
    List<ChannelSession> selectByChannel(@Param("channelId") Long channelId);

    @Select("SELECT * FROM hub_channel_session ORDER BY last_message_at DESC, id DESC LIMIT #{limit}")
    List<ChannelSession> selectRecent(@Param("limit") int limit);

    /**
     * 消息计数与活跃时间自增。
     *
     * <p>用 SQL 自增而不是"读出来 +1 再写回"：并发来消息时会丢更新。
     * 也顺带把 status 拉回 ACTIVE —— 上次关闭的会话被再次使用时应当复活，
     * 否则用户会发现"发了消息但界面显示会话已关闭"。
     */
    @Update("UPDATE hub_channel_session SET message_count = message_count + 1, "
            + "last_message_at = NOW(3), status = 'ACTIVE', updated_at = NOW(3) WHERE id = #{id}")
    int bumpMessage(@Param("id") Long id);

    /**
     * 给会话锚定项目。
     *
     * <p>单独一条 SQL 而不是 {@code updateById}：后者会把实体里没读到的字段
     * 一起写回 null（比如 context_token），而这条更新是在消息处理的中途执行的，
     * 紧接着就要用 context_token 回复用户 —— 覆盖掉就等于把回复渠道弄断了。
     */
    @Update("UPDATE hub_channel_session SET project_id = #{projectId}, updated_at = NOW(3) "
            + "WHERE id = #{id}")
    int bindProject(@Param("id") Long id, @Param("projectId") Long projectId);
}
