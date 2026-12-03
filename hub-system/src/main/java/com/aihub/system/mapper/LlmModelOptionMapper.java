package com.aihub.system.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

/**
 * 可选模型清单。
 *
 * <p>复用 V7 建的 {@code hub_model_option} 表，不重复建表 —— 小明的模型和 Agent 的模型
 * 是同一个账号下的同一批模型，清单必须一致，否则会出现"页面上 Agent 能选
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

    /** 按供应商过滤的清单。设置页切了供应商，模型下拉要跟着变。 */
    @Select("SELECT provider, model_id AS modelId, display_name AS displayName, note "
            + "FROM hub_model_option WHERE enabled = 1 AND provider = #{provider} ORDER BY sort_no, id")
    List<Map<String, Object>> selectEnabledByProvider(@Param("provider") String provider);

    @Select("SELECT COUNT(*) FROM hub_model_option WHERE enabled = 1 AND model_id = #{modelId}")
    int countEnabled(@Param("modelId") String modelId);

    @Select("SELECT COUNT(*) FROM hub_model_option WHERE enabled = 1 "
            + "AND provider = #{provider} AND model_id = #{modelId}")
    int countEnabledInProvider(@Param("provider") String provider, @Param("modelId") String modelId);

    @Select("SELECT provider FROM hub_model_option WHERE enabled = 1 AND model_id = #{modelId} LIMIT 1")
    String providerOf(@Param("modelId") String modelId);

    /**
     * 该模型能装多少 token。
     *
     * <p>返回 null 表示没登记过 —— 这时前端不画占比，而不是按一个猜的数字画。
     * 宁可缺一块，也不要给用户一个"用了 37%"的假进度条。
     */
    @Select("SELECT context_window FROM hub_model_option "
            + "WHERE provider = #{provider} AND model_id = #{modelId} LIMIT 1")
    Integer contextWindow(@Param("provider") String provider, @Param("modelId") String modelId);

    @Select("SELECT COUNT(*) FROM hub_model_option WHERE provider = #{provider}")
    int countByProvider(@Param("provider") String provider);

    @Insert("INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no) "
            + "VALUES (#{provider}, #{modelId}, #{displayName}, #{note}, 1, #{sortNo}) "
            + "ON DUPLICATE KEY UPDATE display_name = VALUES(display_name), note = VALUES(note), "
            + "sort_no = VALUES(sort_no), enabled = 1")
    int upsertModel(@Param("provider") String provider,
                    @Param("modelId") String modelId,
                    @Param("displayName") String displayName,
                    @Param("note") String note,
                    @Param("sortNo") Integer sortNo);

    @Delete("DELETE FROM hub_model_option WHERE provider = #{provider} AND model_id = #{modelId}")
    int deleteModel(@Param("provider") String provider, @Param("modelId") String modelId);

    @Update("UPDATE hub_model_option SET enabled = #{enabled} "
            + "WHERE provider = #{provider} AND model_id = #{modelId}")
    int setModelEnabled(@Param("provider") String provider,
                        @Param("modelId") String modelId,
                        @Param("enabled") Integer enabled);
}
