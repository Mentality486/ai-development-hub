package com.aihub.channel.mapper;

import com.aihub.channel.entity.HubChannel;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface HubChannelMapper extends BaseMapper<HubChannel> {

    @Select("SELECT * FROM hub_channel ORDER BY is_default DESC, id")
    List<HubChannel> selectAll();

    @Select("SELECT * FROM hub_channel WHERE channel_key = #{key}")
    HubChannel selectByKey(@Param("key") String key);

    @Select("SELECT * FROM hub_channel WHERE is_default = 1 AND enabled = 1 ORDER BY id LIMIT 1")
    HubChannel selectDefault();

    /**
     * 写连通状态。
     *
     * <p>错误信息必须能被清空 —— 用显式 SQL 而不是 {@code updateById}，
     * 后者跳过 null 字段，会让"上次失败了"的错误永远挂在页面上（本项目已踩过两次）。
     */
    @Update("UPDATE hub_channel SET status = #{status}, last_error = #{error}, "
            + "last_heartbeat_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id,
                     @Param("status") String status,
                     @Param("error") String error);
}
