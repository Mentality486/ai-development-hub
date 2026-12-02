package com.aihub.system.llm;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 总指挥（小明）自己用的大模型参数。
 *
 * <p>与 {@code hub.model-relay.*} 是两件不同的事，不要合并：
 * <ul>
 *   <li>{@code hub.model-relay} 是给<b>子进程 Agent</b>（Claude Code / Codex / OpenCode）
 *       注入环境变量用的，那些 Agent 由 ACP 协议驱动。</li>
 *   <li>本配置是<b>小明本体</b>的对话模型，走 OpenAI 兼容的 {@code /chat/completions} 直连。</li>
 * </ul>
 * 混在一起会出现"改小明的模型把 Agent 弄坏"这种耦合。
 *
 * <p>注意：这里不存 API Key。Key 从环境变量读（变量名由数据库 hub_llm_provider.api_key_env
 * 指定），因为需求明令密钥不得进日志、也不该躺在库里被 SELECT 出来。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hub.llm")
public class LlmProperties {

    /** 总开关。关掉后所有对话请求直接报错，不会悄悄走别的通道。 */
    private boolean enabled = true;

    /** 兜底 baseUrl：数据库里查不到 provider 时用它。 */
    private String baseUrl = "https://api.deepseek.com/v1";

    /** 兜底模型 ID。必须是真实 API 名（deepseek-flash / deepseek-v4-pro）。 */
    private String model = "deepseek-flash";

    /** 兜底密钥所在的环境变量名。 */
    private String apiKeyEnv = "DEEPSEEK_API_KEY";

    /** 单次请求超时（秒）。小明的活是"想"而不是"跑代码"，不需要几分钟。 */
    private int timeoutSeconds = 120;

    /** 连接超时（秒）。 */
    private int connectTimeoutSeconds = 10;

    /** 默认最大输出 token。 */
    private int maxTokens = 4096;

    /**
     * 是否把 reasoning_content 透传给前端。
     * DeepSeek V4 是推理模型，思考过程单独返回；默认丢弃，只在需要排障时打开。
     */
    private boolean exposeReasoning = false;
}
