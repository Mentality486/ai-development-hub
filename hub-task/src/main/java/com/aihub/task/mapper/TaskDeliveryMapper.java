package com.aihub.task.mapper;

import com.aihub.task.entity.TaskDelivery;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TaskDeliveryMapper extends BaseMapper<TaskDelivery> {

    /**
     * 按任务查交付物。
     *
     * <p>不返回 diff 全文：列表/详情首屏不该被几十万字符拖住。要全文走
     * {@link #selectDiff(Long)}。
     */
    @Select("SELECT id, task_id, task_no, diff_truncated, added_lines, deleted_lines, "
            + "commit_sha, commit_message, committed_at, changed_files, created_at, updated_at "
            + "FROM hub_task_delivery WHERE task_id = #{taskId}")
    TaskDelivery selectByTask(@Param("taskId") Long taskId);

    @Select("SELECT diff_content FROM hub_task_delivery WHERE task_id = #{taskId}")
    String selectDiff(@Param("taskId") Long taskId);

    /** 任务删除时清掉交付物（没有外键，靠调用方显式清）。 */
    @org.apache.ibatis.annotations.Delete("DELETE FROM hub_task_delivery WHERE task_id = #{taskId}")
    int deleteByTask(@Param("taskId") Long taskId);
}
