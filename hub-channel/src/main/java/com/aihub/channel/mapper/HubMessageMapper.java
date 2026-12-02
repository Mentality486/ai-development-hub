package com.aihub.channel.mapper;

import com.aihub.channel.entity.HubMessage;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface HubMessageMapper extends BaseMapper<HubMessage> {

    @Select("SELECT * FROM hub_message WHERE session_id = #{sessionId} ORDER BY id")
    List<HubMessage> selectBySession(@Param("sessionId") Long sessionId);

    @Select("SELECT * FROM hub_message WHERE session_id = #{sessionId} ORDER BY id DESC LIMIT #{limit}")
    List<HubMessage> selectRecent(@Param("sessionId") Long sessionId, @Param("limit") int limit);

    /**
     * 按外部消息 ID 查是否已处理过。
     *
     * <p>去重必须在服务端做：WeClaw 的 README 明写语音事件会重复推送，
     * 把幂等性寄托在上游去重上是不安全的 —— 上游一改行为我们就会重复执行任务。
     */
    @Select("SELECT COUNT(1) FROM hub_message WHERE session_id = #{sessionId} "
            + "AND external_msg_id = #{externalMsgId}")
    int countByExternalId(@Param("sessionId") Long sessionId,
                          @Param("externalMsgId") String externalMsgId);
}
