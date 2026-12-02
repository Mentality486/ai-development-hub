package com.aihub.agent.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Agent 模型中转：让 Claude Code / Codex / OpenCode 三个工具在不登录官方账号的前提下，
 * 统一跑在 DeepSeek 上，并且允许<b>每个 Agent 单独选模型</b>。
 *
 * <p><b>为什么需要这一层</b>：三个工具默认都要求各自的官方认证——Claude 要 Anthropic 账号、
 * Codex 要 ChatGPT 订阅。但它们都支持改端点，把请求发给任何兼容的 API。
 * DeepSeek 官方提供了 Anthropic 兼容入口（{@code /anthropic}）与 OpenAI 兼容入口（{@code /v1}），
 * 于是三个工具可以共用同一把 key。
 *
 * <p><b>模型是按调用传入的，不是构造时固定的</b>：早期版本把 model 存在字段里，
 * 结果三个 Agent 只能共用一个模型，页面上也改不了。现在 {@link #prepare(String, String)}
 * 每次接收该 Agent 自己选的模型（{@code agent_registry.model_override}），
 * 为 null 时才回落到全局默认（{@code hub.model-relay.model}）。
 *
 * <p><b>三个工具接法不同，不能一套配置通用</b>（均为实测结论）：
 * <ul>
 *   <li>Claude Code：纯环境变量 {@code ANTHROPIC_BASE_URL} / {@code ANTHROPIC_API_KEY}
 *       / {@code ANTHROPIC_MODEL}，配合 {@code CLAUDE_CONFIG_DIR} 指向独立目录避免污染用户配置</li>
 *   <li>Codex：必须写 {@code CODEX_HOME/config.toml} 声明自定义 provider；
 *       <b>不能写 {@code wire_api = "chat"}</b>——0.172 起已移除该值，写了直接启动失败
 *       （报 {@code wire_api = "chat" is no longer supported}）。不写反而能正常协商</li>
 *   <li>OpenCode：写 {@code OPENCODE_CONFIG} 指向的 JSON，模型名要带 provider 前缀
 *       （{@code deepseek/deepseek-flash}）</li>
 * </ul>
 *
 * <p><b>模型 ID 必须用真实 ID</b>：{@code deepseek-v4.1-flash} 是产品名不是 API 模型名，
 * 传了会被拒（{@code The supported API model names are deepseek-flash, deepseek-v4-pro}）。
 * 正确的两个 ID 是 {@code deepseek-flash} 与 {@code deepseek-v4-pro}。
 *
 * <p>配置目录放在 {@code ~/ai-hub/runtime/agent-profiles/{agentKey}/} 而不是 /tmp：
 * Codex 明确拒绝在临时目录下创建 helper 二进制，会告警并削弱能力。
 */
@Component
public class AgentModelRelay {

    private static final Logger log = LoggerFactory.getLogger(AgentModelRelay.class);

    /** 每个 Agent 一份独立配置目录，互不干扰，也不碰用户的 ~/.claude、~/.codex。 */
    private static final Path PROFILE_ROOT = Path.of("/home/wangchong/ai-hub/runtime/agent-profiles");

    /** 一次中转的落地结果。relayed=false 时 env 为空，Agent 按其原生方式运行。 */
    public record Applied(boolean relayed, String model, Map<String, String> env) {
    }

    private final boolean enabled;
    private final String apiKey;
    private final String anthropicBaseUrl;
    private final String openaiBaseUrl;
    private final String defaultModel;

    public AgentModelRelay(ModelRelayProperties props) {
        this.enabled = props.isEnabled();
        this.apiKey = props.getApiKey() == null ? "" : props.getApiKey().trim();
        this.anthropicBaseUrl = props.getAnthropicBaseUrl();
        this.openaiBaseUrl = props.getOpenaiBaseUrl();
        this.defaultModel = props.getModel();
    }

    /** 中转是否真正生效（开关打开且配置了 key）。key 缺失时静默回落到原生模式。 */
    public boolean active() {
        return enabled && !apiKey.isBlank();
    }

    /** 全局默认模型，供未指定 override 的 Agent 使用。 */
    public String defaultModel() {
        return defaultModel;
    }

    /**
     * 某个 Agent 实际会用的模型：指定了 override 就用它，否则用全局默认。
     * 前端展示"这个 Agent 现在用什么模型"也应该走这里，避免两处判断逻辑不一致。
     */
    public String resolveModel(String modelOverride) {
        if (modelOverride == null || modelOverride.isBlank()) {
            return defaultModel;
        }
        return modelOverride.trim();
    }

    /** 兼容旧调用：不指定 override，使用全局默认。 */
    public Applied prepare(String agentKey) {
        return prepare(agentKey, null);
    }

    /**
     * 为某个 Agent 准备中转环境：写它需要的配置文件，返回要注入子进程的环境变量。
     *
     * @param agentKey      注册表里的 agent_key，决定用哪种接法
     * @param modelOverride 该 Agent 单独指定的模型，null/空 表示跟随全局默认
     *                      <p>任何失败都只记日志并回落原生模式——配置层出问题不应该让整个执行链路不可用。
     */
    public Applied prepare(String agentKey, String modelOverride) {
        if (!active()) {
            return new Applied(false, null, Map.of());
        }
        String model = resolveModel(modelOverride);
        try {
            Path dir = PROFILE_ROOT.resolve(agentKey);
            Files.createDirectories(dir);
            Map<String, String> env = switch (agentKey) {
                case "claude-code" -> claudeEnv(dir, model);
                case "codex" -> codexEnv(dir, model);
                case "opencode" -> opencodeEnv(dir, model);
                default -> {
                    log.warn("Agent [{}] 无已知的中转接法，按原生模式运行", agentKey);
                    yield Map.of();
                }
            };
            if (env.isEmpty()) {
                return new Applied(false, null, Map.of());
            }
            log.info("Agent [{}] 已切入中转模型 {}（配置目录 {}）", agentKey, model, dir);
            return new Applied(true, model, env);
        } catch (IOException | RuntimeException e) {
            log.warn("Agent [{}] 中转配置失败，回落原生模式: {}", agentKey, e.getMessage());
            return new Applied(false, null, Map.of());
        }
    }

    // ------------------------------------------------------------ Claude Code

    private Map<String, String> claudeEnv(Path dir, String model) throws IOException {
        // 独立配置目录里写一份 settings.json。
        //
        // permissions.defaultMode 必须是 "default"（界面上的 Manual），不能留默认值。
        // 实测代价：不写这一项时会话起在 auto 模式，而 auto 模式的安全检查跑在
        // Anthropic 服务端；走 DeepSeek 中转时那个检查根本不可用，结果是
        // 「没人能被问、于是所有需要检查的动作一律被拒」——Claude 会明确说出
        // "Bash is disabled in this session because the auto-mode safety check isn't available"，
        // 连 javac 都跑不了，等于交出一个没验证过的改动。
        // 设成 default 之后，Bash/编辑都会作为 session/request_permission 抛给 Hub，
        // 由 PermissionPolicy 统一审批（实测 PERM_COUNT=1 且命令真实执行输出 COMPILE_OK）。
        Files.writeString(dir.resolve("settings.json"), """
                {
                  "permissions": {
                    "defaultMode": "default"
                  },
                  "env": {
                    "CLAUDE_CODE_MAX_CONTEXT_TOKENS": "1048576",
                    "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1"
                  }
                }
                """, StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("ANTHROPIC_BASE_URL", anthropicBaseUrl);
        env.put("ANTHROPIC_API_KEY", apiKey);
        env.put("ANTHROPIC_MODEL", model);
        // 小模型也指同一个：走中转时没有便宜的小模型可分流，指向不存在的名字会直接失败
        env.put("ANTHROPIC_SMALL_FAST_MODEL", model);
        env.put("CLAUDE_CONFIG_DIR", dir.toString());
        return env;
    }

    // ----------------------------------------------------------------- Codex

    private Map<String, String> codexEnv(Path dir, String model) throws IOException {
        // 注意：不写 wire_api。写了 "chat" 会报 no longer supported，"responses" 则要求
        // DeepSeek 提供 Responses API（它没有）。留空让 Codex 自己协商，实测可正常工作。
        Files.writeString(dir.resolve("config.toml"), """
                model = "%s"
                model_provider = "deepseek"

                [model_providers.deepseek]
                name = "DeepSeek"
                base_url = "%s"
                env_key = "DEEPSEEK_API_KEY"
                """.formatted(model, openaiBaseUrl), StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("CODEX_HOME", dir.toString());
        env.put("DEEPSEEK_API_KEY", apiKey);
        return env;
    }

    // -------------------------------------------------------------- OpenCode

    private Map<String, String> opencodeEnv(Path dir, String model) throws IOException {
        // models 里把两个已知模型都声明出来，切换时只改根上的 model 字段即可，
        // 不会因为选了另一个模型而报"未知模型"。
        Files.writeString(dir.resolve("opencode.json"), """
                {
                  "$schema": "https://opencode.ai/config.json",
                  "provider": {
                    "deepseek": {
                      "npm": "@ai-sdk/openai-compatible",
                      "name": "DeepSeek",
                      "options": {
                        "baseURL": "%s",
                        "apiKey": "{env:DEEPSEEK_API_KEY}"
                      },
                      "models": {
                        "deepseek-flash": { "name": "DeepSeek V4.1 Flash" },
                        "deepseek-v4-pro": { "name": "DeepSeek V4 Pro" }
                      }
                    }
                  },
                  "model": "deepseek/%s"
                }
                """.formatted(openaiBaseUrl, model), StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_CONFIG", dir.resolve("opencode.json").toString());
        env.put("DEEPSEEK_API_KEY", apiKey);
        return env;
    }
}
