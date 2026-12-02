package com.aihub.project.mapper;

import com.aihub.project.entity.HubProject;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface HubProjectMapper extends BaseMapper<HubProject> {

    @Select("SELECT * FROM hub_project ORDER BY status, id")
    List<HubProject> selectAll();

    @Select("SELECT * FROM hub_project WHERE status = 'ACTIVE' ORDER BY id")
    List<HubProject> selectActive();

    @Select("SELECT * FROM hub_project WHERE project_no = #{projectNo}")
    HubProject selectByNo(@Param("projectNo") String projectNo);

    @Select("SELECT * FROM hub_project WHERE local_path = #{localPath}")
    HubProject selectByPath(@Param("localPath") String localPath);

    /**
     * 任务计数自增。
     *
     * <p>用 SQL 自增而不是"读出来 +1 再写回"：并发建任务时会丢更新。
     */
    @Update("UPDATE hub_project SET task_total = task_total + 1, updated_at = NOW(3) WHERE id = #{id}")
    int bumpTaskTotal(@Param("id") Long id);

    @Update("UPDATE hub_project SET task_success = task_success + 1, updated_at = NOW(3) WHERE id = #{id}")
    int bumpTaskSuccess(@Param("id") Long id);
}
