package com.aihub.project.mapper;

import com.aihub.project.entity.ProjectConfig;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ProjectConfigMapper extends BaseMapper<ProjectConfig> {

    @Select("SELECT * FROM hub_project_config WHERE project_id = #{projectId} ORDER BY id")
    List<ProjectConfig> selectByProject(@Param("projectId") Long projectId);

    @Select("SELECT * FROM hub_project_config WHERE project_id = #{projectId} AND config_key = #{key}")
    ProjectConfig selectByKey(@Param("projectId") Long projectId, @Param("key") String key);

    @Delete("DELETE FROM hub_project_config WHERE project_id = #{projectId}")
    int deleteByProject(@Param("projectId") Long projectId);
}
