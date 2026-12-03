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

    /**
     * 某人能用的 ACTIVE 项目：自己负责的 + 公共的。
     *
     * <p>写成一个查询而不是"先查全部再过滤"：过滤散在 Java 里，
     * 项目中心和提示词各写一遍，迟早有一处漏掉公共项目或漏掉自己那条。
     */
    @Select("""
            SELECT * FROM hub_project
            WHERE status = 'ACTIVE' AND (owner_user_id = #{userId} OR owner_user_id IS NULL)
            ORDER BY id
            """)
    List<HubProject> selectActiveForUser(@Param("userId") Long userId);

    /** 某人负责的全部项目（含归档），项目中心页面用。 */
    @Select("SELECT * FROM hub_project WHERE owner_user_id = #{userId} ORDER BY status, id")
    List<HubProject> selectByOwner(@Param("userId") Long userId);

    /** 项目改归属。显式 SQL，因为 updateById 跳过 null —— "收回成公共项目"会静默失败。 */
    @Update("UPDATE hub_project SET owner_user_id = #{ownerUserId}, updated_at = NOW(3) WHERE id = #{id}")
    int updateOwner(@Param("id") Long id, @Param("ownerUserId") Long ownerUserId);

    /**
     * 把这个人负责的项目退回公共。
     *
     * <p>删账号时必须调：{@code owner_user_id} 是裸 bigint，没有外键
     * （见 V23 的理由 —— 项目是资产，账号是账号，账号没了项目该退回无主而不是消失）。
     * 不清的话项目仍然挂在一个不存在的 id 上，<b>而且没人能再看到它</b>：
     * {@code selectActiveForUser} 的条件是 {@code owner_user_id = 我 OR IS NULL}，
     * 一个指向幽灵账号的项目两条都不满足 —— 它在列表里彻底消失，
     * 但库里还在、目录还在、Agent 还能跑，属于最难排查的一类"数据不见了"。
     *
     * <p>退回 NULL = 公共项目，全员可见。这是 V23 已经定义好的语义，
     * 也是唯一不丢信息的选择。
     */
    @Update("UPDATE hub_project SET owner_user_id = NULL, updated_at = NOW(3) "
            + "WHERE owner_user_id = #{userId}")
    int detachOwner(@Param("userId") Long userId);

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
