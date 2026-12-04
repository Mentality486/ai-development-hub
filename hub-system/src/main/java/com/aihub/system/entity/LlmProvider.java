package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 大模型供应商接入点。
 *
 * <p>只存"怎么连"，<b>不存密钥</b>：{@code apiKeyEnv} 记的是环境变量名，
 * 密钥本身由 deploy/.env 注入进程环境。这样即使数据库被导出，也拿不到可用的凭据。
 */
@Data
@TableName("hub_llm_provider")
public class LlmProvider {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 标识，如 deepseek。 */
    private String providerKey;

    private String displayName;

    /** OpenAI 兼容根地址，不带 /chat/completions。 */
    private String baseUrl;

    /**
     * 存密钥的环境变量名，如 DEEPSEEK_API_KEY。
     *
     * <p>这是"运维通道"：部署时往 deploy/.env 里写一次，所有人共用。
     * 团队形态下每个人要用自己的账号，所以还有 {@link #apiKeyCipher}。
     * 两者的优先级见 {@code ProviderKeys}：页面填的优先，这里兜底。
     */
    private String apiKeyEnv;

    /**
     * 用户在页面上填的密钥，<b>AES-GCM 密文</b>（前缀 {@code v1:}）。
     *
     * <p>主密钥在 {@code ~/ai-hub/runtime/master.key}，不在库里 ——
     * 所以数据库被导走也换不出明文。{@code null} 表示"没在页面上填过"。
     */
    private String apiKeyCipher;

    /** 用的哪个预设（deepseek / zhipu / openrouter / custom …），只用于页面回显与图标。 */
    private String presetKey;

    /** 模型名前缀。有的渠道要求 deepseek/xxx，直连的 OpenAI 兼容接口不需要。 */
    private String modelPrefix;

    private Integer enabled;

    private Integer sortNo;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
