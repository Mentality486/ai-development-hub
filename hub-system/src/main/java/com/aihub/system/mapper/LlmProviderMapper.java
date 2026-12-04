package com.aihub.system.mapper;

import com.aihub.system.entity.LlmProvider;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface LlmProviderMapper extends BaseMapper<LlmProvider> {

    @Select("SELECT * FROM hub_llm_provider WHERE provider_key = #{key}")
    LlmProvider selectByKey(@Param("key") String key);

    /** 全部启用的供应商，按 sort_no 排。设置页的供应商下拉用它。 */
    @Select("SELECT * FROM hub_llm_provider WHERE enabled = 1 ORDER BY sort_no, id")
    List<LlmProvider> selectEnabled();

    /**
     * 更新一个已存在供应商的接入信息。
     *
     * <p>用显式 SQL 而不是 {@code updateById}：后者默认跳过 null 字段，
     * 而"把 model_prefix 清空"是合法操作 —— 本项目已经因为这个坑踩过三次。
     */
    @Update("UPDATE hub_llm_provider SET display_name = #{displayName}, base_url = #{baseUrl}, "
            + "api_key_env = #{apiKeyEnv}, model_prefix = #{modelPrefix}, enabled = #{enabled}, "
            + "sort_no = #{sortNo}, preset_key = #{presetKey}, updated_at = NOW(3) "
            + "WHERE provider_key = #{providerKey}")
    int updateByKey(@Param("providerKey") String providerKey,
                    @Param("displayName") String displayName,
                    @Param("baseUrl") String baseUrl,
                    @Param("apiKeyEnv") String apiKeyEnv,
                    @Param("modelPrefix") String modelPrefix,
                    @Param("enabled") Integer enabled,
                    @Param("sortNo") Integer sortNo,
                    @Param("presetKey") String presetKey);

    /**
     * 单独更新密钥密文。
     *
     * <p>不与 {@link #updateByKey} 合并：改密钥和改地址是两件事，语义上就该分开 ——
     * 「只换一把 key，别的都不动」是最常见的操作，合并后调用方每次都得把其余字段原样传一遍，
     * 传漏一个就把配置改坏了。{@code null} 表示"清掉页面填的 key，回落到环境变量"，
     * 因此这里必须用显式 SQL（{@code updateById} 跳过 null 字段）。
     */
    @Update("UPDATE hub_llm_provider SET api_key_cipher = #{cipher}, updated_at = NOW(3) "
            + "WHERE provider_key = #{providerKey}")
    int updateKeyCipher(@Param("providerKey") String providerKey,
                        @Param("cipher") String cipher);

    /** 连带删掉该供应商下的模型，避免留下指向不存在供应商的孤儿行。 */
    @Delete("DELETE FROM hub_model_option WHERE provider = #{providerKey}")
    int deleteModels(@Param("providerKey") String providerKey);
}
