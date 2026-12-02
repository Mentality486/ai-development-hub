package com.aihub.agent.mapper;

import com.aihub.agent.entity.ModelOption;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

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
}
