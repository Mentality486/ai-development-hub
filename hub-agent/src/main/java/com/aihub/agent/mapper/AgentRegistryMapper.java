package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentRegistry;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface AgentRegistryMapper extends BaseMapper<AgentRegistry> {

    @Select("SELECT * FROM agent_registry WHERE agent_key = #{agentKey}")
    AgentRegistry selectByKey(String agentKey);

    @Select("SELECT * FROM agent_registry WHERE enabled = 1 ORDER BY id")
    List<AgentRegistry> selectEnabled();

    /**
     * 强制写入 model，允许写入 NULL。
     * MyBatis-Plus 的 updateById 会跳过 null 字段，清空字段必须走显式 SQL。
     */
    @Update("UPDATE agent_registry SET model = #{model}, updated_at = NOW() WHERE id = #{id}")
    int updateModel(@Param("id") Long id, @Param("model") String model);
}
