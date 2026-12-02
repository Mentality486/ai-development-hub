package com.aihub.agent.mapper;

import com.aihub.agent.entity.ModelOption;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface ModelOptionMapper extends BaseMapper<ModelOption> {

    /** 启用中的模型，按 sort_no 排序，直接给前端下拉框用。 */
    @Select("SELECT provider, model_id AS modelId, display_name AS displayName, note "
            + "FROM hub_model_option WHERE enabled = 1 ORDER BY sort_no, id")
    List<Map<String, Object>> selectEnabled();

    /** 只要 ID，用于校验用户传的模型是否合法。 */
    @Select("SELECT model_id FROM hub_model_option WHERE enabled = 1")
    List<String> selectEnabledIds();

    /**
     * 把所有模型置为不可选。
     *
     * <p>换供应商时先全关、再按新供应商逐个打开，比"算差集逐个关"简单且不会漏。
     * 行数是个位数，全量更新的代价可以忽略。
     */
    @Update("UPDATE hub_model_option SET enabled = 0, updated_at = NOW() WHERE enabled = 1")
    int disableAll();

    /**
     * 按 (provider, model_id) 幂等写入并置为可选。
     *
     * <p>用 ON DUPLICATE KEY UPDATE 而不是先查后插：并发启动两个实例时
     * "查到不存在→插入"之间会撞唯一键。
     */
    @Update("INSERT INTO hub_model_option (provider, model_id, display_name, note, enabled, sort_no) "
            + "VALUES (#{provider}, #{modelId}, #{displayName}, NULL, 1, #{sortNo}) "
            + "ON DUPLICATE KEY UPDATE display_name = VALUES(display_name), "
            + "enabled = 1, sort_no = VALUES(sort_no), updated_at = NOW()")
    int upsertEnabled(@Param("provider") String provider,
                      @Param("modelId") String modelId,
                      @Param("displayName") String displayName,
                      @Param("sortNo") int sortNo);
}
