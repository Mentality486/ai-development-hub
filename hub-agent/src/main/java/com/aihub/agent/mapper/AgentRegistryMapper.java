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
     * 全部 Agent，含已停用的。
     *
     * <p>为什么需要这个：列表页曾经调 {@link #selectEnabled()}，于是"停用"等于从界面上消失，
     * 用户再也点不到"启用"把它拉回来——这是"停用下线了不能重新连接上线"的直接原因。
     * 管理页面必须能看到自己停用的东西。
     */
    @Select("SELECT * FROM agent_registry ORDER BY id")
    List<AgentRegistry> selectAll();

    /** 强制写入 model_override，允许写 NULL 表示"跟随全局默认"。 */
    @Update("UPDATE agent_registry SET model_override = #{model}, updated_at = NOW() WHERE id = #{id}")
    int updateModelOverride(@Param("id") Long id, @Param("model") String model);

    /** 单独写状态与错误信息，用于停用/启用这种"不经探测的状态变更"。 */
    @Update("UPDATE agent_registry SET status = #{status}, last_error = #{error}, "
            + "last_checked_at = NOW(), updated_at = NOW() WHERE id = #{id}")
    int updateStatusAndError(@Param("id") Long id,
                             @Param("status") String status,
                             @Param("error") String error);

    /**
     * 强制写入 model，允许写入 NULL。
     * MyBatis-Plus 的 updateById 会跳过 null 字段，清空字段必须走显式 SQL。
     */
    @Update("UPDATE agent_registry SET model = #{model}, updated_at = NOW() WHERE id = #{id}")
    int updateModel(@Param("id") Long id, @Param("model") String model);
}
