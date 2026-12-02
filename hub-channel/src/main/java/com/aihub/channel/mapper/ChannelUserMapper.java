package com.aihub.channel.mapper;

import com.aihub.channel.entity.ChannelUser;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
}
