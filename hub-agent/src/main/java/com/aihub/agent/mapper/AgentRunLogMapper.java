package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentRunLog;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AgentRunLogMapper extends BaseMapper<AgentRunLog> {

    @Select("SELECT * FROM agent_run_log WHERE run_id = #{runId} ORDER BY seq ASC LIMIT #{limit}")
    List<AgentRunLog> selectByRun(Long runId, int limit);

    @Select("SELECT COALESCE(MAX(seq), 0) FROM agent_run_log WHERE run_id = #{runId}")
    int maxSeq(Long runId);

    /** 日志按 run 归档删除，配合 flyway 时长策略避免无限膨胀。 */
    @Delete("DELETE FROM agent_run_log WHERE run_id = #{runId}")
    int deleteByRun(Long runId);
}
