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

    /** 存密钥的环境变量名，如 DEEPSEEK_API_KEY。绝不存密钥本身。 */
    private String apiKeyEnv;

    /** 模型名前缀。有的渠道要求 deepseek/xxx，直连的 OpenAI 兼容接口不需要。 */
    private String modelPrefix;

    private Integer enabled;

    private Integer sortNo;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
