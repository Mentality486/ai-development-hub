package com.aihub.agent.runtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 模型中转配置。对应 application.yml 的 {@code hub.model-relay.*}，
 * 实际值来自 {@code deploy/.env}（不进 Git）。
 *
 * <p>缺 key 时 {@link AgentModelRelay#active()} 返回 false，整条链路自动回落原生模式，
 * 不会因为少配一个环境变量就起不来。
 *
 * <p><b>为什么要有 provider-key / api-key-env / models 这三个字段</b>：
 * 直连 DeepSeek 和经 magpie 这类本地网关中转，工具侧的差异不只是"地址不一样"：
 * <ul>
 *   <li>模型名不同：直连是 {@code deepseek-flash}，走 magpie 是 {@code workbuddy/deepseek-v4.1-flash}</li>
 *   <li>provider 键不同：写进 Codex 的 {@code model_provider} 与 OpenCode 的 provider 键，
 *       magpie 下要叫 {@code magpie}，否则两处配置对不上</li>
 *   <li>密钥变量名不同：{@code DEEPSEEK_API_KEY} vs {@code MAGPIE_API_KEY}</li>
 * </ul>
 * 早期版本把这些写死在代码里，结果"想换一家中转"必须改代码重新打包 —— 这不对，
 * 换供应商应当只是改一行环境变量。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hub.model-relay")
public class ModelRelayProperties {

    /** 总开关。关掉即让三个 Agent 按各自原生认证方式运行。 */
    private boolean enabled = true;

    /** 中转用的 API Key，来自环境变量（变量名见 {@link #apiKeyEnv}）。 */
    private String apiKey = "";

    /** Claude Code 走 Anthropic 兼容入口。 */
    private String anthropicBaseUrl = "https://api.deepseek.com/anthropic";

    /** Codex / OpenCode 走 OpenAI 兼容入口。 */
    private String openaiBaseUrl = "https://api.deepseek.com/v1";

    /**
     * 供应商标识。会写进 Codex 的 {@code model_provider} 与 OpenCode 配置里的 provider 键。
     * 直连 DeepSeek 用 {@code deepseek}；经 magpie 网关用 {@code magpie}。
     */
    private String providerKey = "deepseek";

    /**
     * 注入给子进程的密钥环境变量名。Codex 的 {@code env_key} 与 OpenCode 的
     * {@code {env:XXX}} 都会引用它，两边必须与这里一致。
     */
    private String apiKeyEnv = "DEEPSEEK_API_KEY";

    /**
     * 默认模型。必须是供应商的真实 API 模型名，不是产品名：
     * 直连 DeepSeek 用 {@code deepseek-flash} / {@code deepseek-v4-pro}；
     * 走 magpie 用带供应商前缀的 {@code workbuddy/deepseek-v4.1-flash}。
     */
    private String model = "deepseek-flash";

    /**
     * 在 OpenCode 配置里预先声明的模型清单。
     *
     * <p>为什么需要：OpenCode 只认自己配置里声明过的模型名，没声明就报未知模型。
     * 把所有可切换的模型都声明出来，改 {@code model} 字段时才能任意切而不报错。
     */
    private List<String> models = List.of("deepseek-flash", "deepseek-v4-pro");
}
