package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentStatusHistory;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AgentStatusHistoryMapper extends BaseMapper<AgentStatusHistory> {

    @Select("SELECT * FROM agent_status_history WHERE agent_id = #{agentId} ORDER BY id DESC LIMIT #{limit}")
    List<AgentStatusHistory> selectRecent(Long agentId, int limit);
}
