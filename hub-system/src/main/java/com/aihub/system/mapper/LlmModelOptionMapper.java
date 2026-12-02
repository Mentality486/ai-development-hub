package com.aihub.system.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 可选模型清单。
 *
 * <p>复用 V7 建的 {@code hub_model_option} 表，不重复建表 —— 小明的模型和 Agent 的模型
 * 是同一个 DeepSeek 账号下的同一批模型，清单必须一致，否则会出现"页面上 Agent 能选
 * v4-pro，小明却选不到"这种割裂。
 *
 * <p>hub-system 不依赖 hub-agent，所以这里另写一个只读 mapper，而不是复用
 * {@code com.aihub.agent.mapper.ModelOptionMapper}。两行 SQL 换掉一个模块间依赖是划算的。
 */
@Mapper
public interface LlmModelOptionMapper {

    @Select("SELECT provider, model_id AS modelId, display_name AS displayName, note "
            + "FROM hub_model_option WHERE enabled = 1 ORDER BY sort_no, id")
    List<Map<String, Object>> selectEnabled();

    @Select("SELECT COUNT(*) FROM hub_model_option WHERE enabled = 1 AND model_id = #{modelId}")
    int countEnabled(@Param("modelId") String modelId);

    @Select("SELECT provider FROM hub_model_option WHERE enabled = 1 AND model_id = #{modelId} LIMIT 1")
    String providerOf(@Param("modelId") String modelId);
}
