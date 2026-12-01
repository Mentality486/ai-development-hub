package com.aihub.task.mapper;

import com.aihub.task.entity.TaskLog;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface TaskLogMapper extends BaseMapper<TaskLog> {

    @Select("SELECT * FROM hub_task_log WHERE task_id = #{taskId} ORDER BY id ASC LIMIT #{limit}")
    List<TaskLog> selectByTask(@Param("taskId") Long taskId, @Param("limit") int limit);

    @Select("SELECT * FROM hub_task_log WHERE task_id = #{taskId} AND log_type = #{type} ORDER BY id ASC LIMIT #{limit}")
    List<TaskLog> selectByTaskAndType(@Param("taskId") Long taskId, @Param("type") String type, @Param("limit") int limit);
}
