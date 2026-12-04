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

    /**
     * 某个供应商下的全部模型，<b>含已停用的</b>。
     *
     * <p>设置页的模型表格要用它：停用的模型必须还能看见，否则「我明明加过这个模型、
     * 怎么不见了」——而它只是被关掉了。{@code selectEnabledByProvider} 只给调用侧用。
     */
    @Select("SELECT provider, model_id AS modelId, display_name AS displayName, note, "
            + "enabled, sort_no AS sortNo, context_window AS contextWindow "
            + "FROM hub_model_option WHERE provider = #{provider} ORDER BY sort_no, id")
    List<Map<String, Object>> selectAllByProvider(@Param("provider") String provider);

    /**
     * 该供应商下有几个<b>可用</b>模型。
     *
     * <p>原来这里不过滤 {@code enabled}，于是「供应商下拉框有一个模型停用了的选项」
     * 照样是可选状态，切过去之后 `switchProvider` 又因为 `selectEnabledByProvider` 为空
     * 报「还没有可用的模型」—— 两处对"有没有模型"的判断不一致，用户看到的是
     * 一个能点但点了必然失败的选项。
     */
    @Select("SELECT COUNT(*) FROM hub_model_option WHERE enabled = 1 AND provider = #{provider}")
    int countByProvider(@Param("provider") String provider);

    /** 该供应商下有几条记录（含停用），用于算 sort_no，避免新加的模型排到停用项前面。 */
    @Select("SELECT COUNT(*) FROM hub_model_option WHERE provider = #{provider}")
    int countAnyByProvider(@Param("provider") String provider);

    @Insert("INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no, context_window) "
            + "VALUES (#{provider}, #{modelId}, #{displayName}, #{note}, 1, #{sortNo}, #{contextWindow}) "
            + "ON DUPLICATE KEY UPDATE display_name = VALUES(display_name), note = VALUES(note), "
            + "sort_no = VALUES(sort_no), context_window = VALUES(context_window), enabled = 1")
    int upsertModel(@Param("provider") String provider,
                    @Param("modelId") String modelId,
                    @Param("displayName") String displayName,
                    @Param("note") String note,
                    @Param("sortNo") Integer sortNo,
                    @Param("contextWindow") Integer contextWindow);

    @Delete("DELETE FROM hub_model_option WHERE provider = #{provider} AND model_id = #{modelId}")
    int deleteModel(@Param("provider") String provider, @Param("modelId") String modelId);

    @Update("UPDATE hub_model_option SET enabled = #{enabled} "
            + "WHERE provider = #{provider} AND model_id = #{modelId}")
    int setModelEnabled(@Param("provider") String provider,
                        @Param("modelId") String modelId,
                        @Param("enabled") Integer enabled);
}
