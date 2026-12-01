package com.aihub.agent.runtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 模型中转配置。对应 application.yml 的 {@code hub.model-relay.*}，
 * 实际值来自 {@code deploy/.env}（不进 Git）。
 *
 * <p>缺 key 时 {@link AgentModelRelay#active()} 返回 false，整条链路自动回落原生模式，
 * 不会因为少配一个环境变量就起不来。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hub.model-relay")
public class ModelRelayProperties {

    /** 总开关。关掉即让三个 Agent 按各自原生认证方式运行。 */
    private boolean enabled = true;

    /** DeepSeek API Key，来自 DEEPSEEK_API_KEY。 */
    private String apiKey = "";

    /** Claude Code 走 Anthropic 兼容入口。 */
    private String anthropicBaseUrl = "https://api.deepseek.com/anthropic";

    /** Codex / OpenCode 走 OpenAI 兼容入口。 */
    private String openaiBaseUrl = "https://api.deepseek.com/v1";

    /**
     * 默认模型。必须是 DeepSeek 的真实 API 模型名：
     * {@code deepseek-flash} 或 {@code deepseek-v4-pro}。
     * 写成产品名 {@code deepseek-v4.1-flash} 会被拒。
     */
    private String model = "deepseek-flash";
}
