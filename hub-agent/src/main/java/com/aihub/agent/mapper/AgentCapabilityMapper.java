package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentCapability;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AgentCapabilityMapper extends BaseMapper<AgentCapability> {

    @Select("SELECT * FROM agent_capability WHERE agent_id = #{agentId} ORDER BY weight DESC")
    List<AgentCapability> selectByAgentId(Long agentId);
}
