package com.aihub.task.mapper;

import com.aihub.task.entity.TaskAgent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface TaskAgentMapper extends BaseMapper<TaskAgent> {

    @Select("SELECT * FROM hub_task_agent WHERE task_id = #{taskId} ORDER BY id ASC")
    List<TaskAgent> selectByTask(@Param("taskId") Long taskId);

    @Select("SELECT * FROM hub_task_agent WHERE task_id = #{taskId} AND role = #{role} ORDER BY id ASC")
    List<TaskAgent> selectByTaskAndRole(@Param("taskId") Long taskId, @Param("role") String role);

    @Update("UPDATE hub_task_agent SET status = #{status}, updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Update("UPDATE hub_task_agent SET session_id = #{sessionId}, updated_at = NOW(3) WHERE id = #{id}")
    int updateSession(@Param("id") Long id, @Param("sessionId") Long sessionId);

    /** Agent 历史成功率：从任务侧统计，比 agent_registry 的累计值更贴近"最近表现"。 */
    @Select("SELECT COUNT(*) FROM hub_task_agent WHERE agent_id = #{agentId} AND status = 'DONE'")
    int countDone(@Param("agentId") Long agentId);

    @Select("SELECT COUNT(*) FROM hub_task_agent WHERE agent_id = #{agentId} AND status = 'FAILED'")
    int countFailed(@Param("agentId") Long agentId);
}
