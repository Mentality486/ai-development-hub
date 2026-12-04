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
     * 某个人能看见的启用接入点：他自己的 + 团队公用的。
     *
     * <p>形状与 {@code HubProjectMapper.selectActiveForUser} 一致
     * （那是 V23 定的「{@code owner = 我 OR IS NULL}」语义）。
     *
     * <p><b>为什么 userId 为 null 时不返回私有行</b>：拿不到身份时
     * 只能认定他"谁也不是"，此时给他看任何人的私有接入点都是在泄露别人的
     * 账号存在性，更别说 key。公用行照旧可见（它们本来就对所有人可见）。
     */
    @Select("SELECT * FROM hub_llm_provider WHERE enabled = 1 "
            + "AND (owner_user_id IS NULL OR owner_user_id = #{userId}) "
            + "ORDER BY sort_no, id")
    List<LlmProvider> selectEnabledForUser(@Param("userId") Long userId);

    /**
     * 列表页能看见的接入点：自己的 + 公用的 + （团队长）其他成员的。
     *
     * <p>比 {@link #selectEnabledForUser} 多放开一条给团队长，理由是
     * 「小李说他昨天还能用、今天 401」这类问题得有人能看见他的配置才能回答；
     * 看不见就只能去改库。注意能看见不等于能改 —— 写权限另有
     * {@code IdentityService.requireProviderWritable} 把关。
     *
     * <p>仍然只返回 {@code enabled = 1}：这个列表同时是「我用哪个脑子」的
     * 下拉数据源，停用的行混进下拉里，用户点了一定失败（"供应商已停用"）。
     */
    @Select("<script>"
            + "SELECT * FROM hub_llm_provider WHERE enabled = 1 "
            + "<if test='!teamLead'>"
            + "  AND (owner_user_id IS NULL OR owner_user_id = #{userId}) "
            + "</if>"
            + "ORDER BY sort_no, id"
            + "</script>")
    List<LlmProvider> selectVisibleForUser(@Param("userId") Long userId,
                                           @Param("teamLead") boolean teamLead);

    /**
     * 只看团队公用（owner 为 NULL）的启用接入点。
     *
     * <p>给"拿不到登录态"的链路用：微信若没绑定系统账号，
     * 就是一个没有身份的访客，只能享用公用接入点。
     */
    @Select("SELECT * FROM hub_llm_provider WHERE enabled = 1 AND owner_user_id IS NULL "
            + "ORDER BY sort_no, id")
    List<LlmProvider> selectEnabledPublic();

    /**
     * 某人名下的私有接入点数量（含停用）。
     *
     * <p>删账号时用来判断"要不要提示团队长这些接入点已无人认领"。
     */
    @Select("SELECT COUNT(*) FROM hub_llm_provider WHERE owner_user_id = #{userId}")
    int countByOwner(@Param("userId") Long userId);

    /**
     * 把某人名下的接入点退回团队公用。
     *
     * <p>删账号时用：不删行 —— 那行可能还挂着别人正在用的模型配置，
     * 删掉会让正在用它的 AI 总管下次说话直接失败。退回公用至少还能用，
     * 而且团队长在页面上看得见、能接手。
     */
    @Update("UPDATE hub_llm_provider SET owner_user_id = NULL, updated_at = NOW(3) "
            + "WHERE owner_user_id = #{userId}")
    int detachOwner(@Param("userId") Long userId);

    /**
     * 更新一个已存在供应商的接入信息。
     *
     * <p>用显式 SQL 而不是 {@code updateById}：后者默认跳过 null 字段，
     * 而"把 model_prefix 清空"是合法操作 —— 本项目已经因为这个坑踩过三次。
     */
    @Update("UPDATE hub_llm_provider SET display_name = #{displayName}, base_url = #{baseUrl}, "
            + "api_key_env = #{apiKeyEnv}, model_prefix = #{modelPrefix}, enabled = #{enabled}, "
            + "sort_no = #{sortNo}, preset_key = #{presetKey}, owner_user_id = #{ownerUserId}, "
            + "updated_at = NOW(3) "
            + "WHERE provider_key = #{providerKey}")
    int updateByKey(@Param("providerKey") String providerKey,
                    @Param("displayName") String displayName,
                    @Param("baseUrl") String baseUrl,
                    @Param("apiKeyEnv") String apiKeyEnv,
                    @Param("modelPrefix") String modelPrefix,
                    @Param("enabled") Integer enabled,
                    @Param("sortNo") Integer sortNo,
                    @Param("presetKey") String presetKey,
                    @Param("ownerUserId") Long ownerUserId);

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
