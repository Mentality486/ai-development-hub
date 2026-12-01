package com.aihub.task.mapper;

import com.aihub.task.entity.TaskStep;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface TaskStepMapper extends BaseMapper<TaskStep> {

    @Select("SELECT * FROM hub_task_step WHERE task_id = #{taskId} ORDER BY seq ASC")
    List<TaskStep> selectByTask(Long taskId);

    /**
     * 取下一个"依赖已满足"的步骤。
     *
     * <p>依赖判断放在 SQL 里：步骤数不多（通常 2-5 个），但依赖链是调度正确性的一部分，
     * 用一条查询算清楚，比在 Java 里循环判断更不容易写错。
     * <code>depends_on</code> 为空表示无前置；否则要求列出的每个 seq 都已 SUCCESS。
     */
    @Select("""
            SELECT s.* FROM hub_task_step s
            WHERE s.task_id = #{taskId} AND s.status = 'PENDING'
              AND NOT EXISTS (
                SELECT 1 FROM hub_task_step d
                WHERE d.task_id = s.task_id
                  AND d.status <> 'SUCCESS'
                  AND FIND_IN_SET(CAST(d.seq AS CHAR), REPLACE(s.depends_on, ' ', '')) > 0
              )
            ORDER BY s.seq ASC LIMIT 1
            """)
    TaskStep selectNextReady(@Param("taskId") Long taskId);

    @Update("UPDATE hub_task_step SET status = #{status}, updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Select("SELECT COUNT(*) FROM hub_task_step WHERE task_id = #{taskId}")
    int countByTask(@Param("taskId") Long taskId);

    @Select("SELECT COUNT(*) FROM hub_task_step WHERE task_id = #{taskId} AND status = 'SUCCESS'")
    int countSuccess(@Param("taskId") Long taskId);
}
