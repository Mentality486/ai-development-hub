package com.aihub.channel.mapper;

import com.aihub.channel.entity.ChannelReject;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChannelRejectMapper extends BaseMapper<ChannelReject> {

    /**
     * 记一次被拒。<b>同渠道同人只保留一行</b>，重复被拒累加次数并刷新时间。
     *
     * <p>用 {@code ON DUPLICATE KEY UPDATE} 而不是"先查再插或更新"：
     * 用户连发几条消息时轮询器是顺序处理的，但多个渠道并发时仍可能同时到，
     * 先查再插会撞唯一键。
     */
    @Insert("INSERT INTO hub_channel_reject "
            + "(channel_id, external_user_id, content, reason, hit_count, first_at, last_at) "
            + "VALUES (#{channelId}, #{externalUserId}, #{content}, #{reason}, 1, NOW(3), NOW(3)) "
            + "ON DUPLICATE KEY UPDATE hit_count = hit_count + 1, "
            + "content = VALUES(content), reason = VALUES(reason), last_at = NOW(3)")
    int upsert(@Param("channelId") Long channelId,
               @Param("externalUserId") String externalUserId,
               @Param("content") String content,
               @Param("reason") String reason);

    /** 最近的被拒记录，最新的在前。管理页面直接展示。 */
    @Select("SELECT * FROM hub_channel_reject WHERE channel_id = #{channelId} "
            + "ORDER BY last_at DESC LIMIT #{limit}")
    List<ChannelReject> selectRecent(@Param("channelId") Long channelId,
                                     @Param("limit") int limit);

    /** 这人处理完了（已加白名单），把记录删掉。 */
    @Delete("DELETE FROM hub_channel_reject WHERE channel_id = #{channelId} "
            + "AND external_user_id = #{externalUserId}")
    int deleteByUser(@Param("channelId") Long channelId,
                     @Param("externalUserId") String externalUserId);

    @Delete("DELETE FROM hub_channel_reject WHERE channel_id = #{channelId}")
    int clearChannel(@Param("channelId") Long channelId);
}
