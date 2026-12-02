package com.aihub.system.mapper;

import com.aihub.system.entity.LlmProvider;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface LlmProviderMapper extends BaseMapper<LlmProvider> {

    @Select("SELECT * FROM hub_llm_provider WHERE provider_key = #{key}")
    LlmProvider selectByKey(@Param("key") String key);
}
