package com.aihub.agent.runtime;

import com.aihub.common.HubPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Agent 模型中转：让 Claude Code / Codex / OpenCode 三个工具在不登录官方账号的前提下，
 * 统一跑在某个 OpenAI / Anthropic 兼容的后端上，并且允许<b>每个 Agent 单独选模型</b>。
 *
 * <p><b>为什么需要这一层</b>：三个工具默认都要求各自的官方认证——Claude 要 Anthropic 账号、
 * Codex 要 ChatGPT 订阅。但它们都支持改端点，把请求发给任何兼容的 API。于是只要有一个
 * 兼容后端（DeepSeek 官方，或 magpie 这类把订阅额度转成标准接口的本地网关），
 * 三个工具就能共用同一把 key。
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
 *   <li>OpenCode：写 {@code OPENCODE_CONFIG} 指向的 JSON，模型名要
 *       {@code provider/模型} 形式（如 {@code magpie/workbuddy/deepseek-v4.1-flash}）</li>
 * </ul>
 *
 * <p><b>模型 ID 必须是供应商的真实 ID</b>：
 * 直连 DeepSeek 时是 {@code deepseek-flash} / {@code deepseek-v4-pro}
 * （{@code deepseek-v4.1-flash} 是产品名，会被拒）；
 * 经 magpie 时是 {@code workbuddy/deepseek-v4.1-flash} 这种带前缀的形式。
 * 两者不可混用 —— 这是切换供应商时最容易踩的坑。
 *
 * <p>配置目录放在 {@code ~/ai-hub/runtime/agent-profiles/{agentKey}/} 而不是 /tmp：
 * Codex 明确拒绝在临时目录下创建 helper 二进制，会告警并削弱能力。
 */
@Component
public class AgentModelRelay {

    private static final Logger log = LoggerFactory.getLogger(AgentModelRelay.class);

    /**
     * 每个 Agent 一份独立配置目录，互不干扰，也不碰用户的 ~/.claude、~/.codex。
     *
     * <p>从 {@link HubPaths} 解析而不是写死绝对路径：写死会让代码只能在某一台机器上跑，
     * 一进 CI（用户是 /home/runner）所有中转测试都会因为写不进目录而失败。
     */
    private static Path profileRoot() {
        return HubPaths.agentProfiles();
    }

    /** 一次中转的落地结果。relayed=false 时 env 为空，Agent 按其原生方式运行。 */
    public record Applied(boolean relayed, String model, Map<String, String> env) {
    }

    private final boolean enabled;
    private final String apiKey;
    private final String anthropicBaseUrl;
    private final String openaiBaseUrl;
    private final String defaultModel;
    private final String providerKey;
    private final String apiKeyEnv;
    private final List<String> models;
    private final AgentAdapterProperties adapters;

    @Autowired
    public AgentModelRelay(ModelRelayProperties props, AgentAdapterProperties adapters) {
        this.enabled = props.isEnabled();
        this.apiKey = props.getApiKey() == null ? "" : props.getApiKey().trim();
        this.anthropicBaseUrl = props.getAnthropicBaseUrl();
        this.openaiBaseUrl = props.getOpenaiBaseUrl();
        this.defaultModel = props.getModel();
        this.providerKey = blankTo(props.getProviderKey(), "deepseek");
        this.apiKeyEnv = blankTo(props.getApiKeyEnv(), "DEEPSEEK_API_KEY");
        this.models = props.getModels() == null || props.getModels().isEmpty()
                ? List.of(this.defaultModel)
                : props.getModels();
        this.adapters = adapters == null ? new AgentAdapterProperties() : adapters;
    }

    /** 测试用便捷构造：不给适配配置就用内置默认（三个已知 Agent 行为不变）。 */
    public AgentModelRelay(ModelRelayProperties props) {
        this(props, null);
    }

    /** 适配配置。永不为 null，调用方不必判空。 */
    public AgentAdapterProperties adapters() {
        return adapters == null ? new AgentAdapterProperties() : adapters;
    }

    private static String blankTo(String v, String def) {
        return v == null || v.isBlank() ? def : v.trim();
    }

    /** 中转是否真正生效（开关打开且配置了 key）。key 缺失时静默回落到原生模式。 */
    public boolean active() {
        return enabled && !apiKey.isBlank();
    }

    /** 全局默认模型，供未指定 override 的 Agent 使用。 */
    public String defaultModel() {
        return defaultModel;
    }

    /** 当前供应商标识，供页面展示"这批 Agent 正在走哪家中转"。 */
    public String providerKey() {
        return providerKey;
    }

    /**
     * 当前供应商下可选的模型清单（含默认模型）。
     *
     * <p>给"同步下拉框选项"用。之所以单独暴露而不是让调用方读配置，
     * 是因为这里做过一次兜底处理（清单为空时退化成只剩默认模型），
     * 两处各写一遍必然有一天不一致。
     */
    public List<String> models() {
        return models;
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
            Path dir = profileRoot().resolve(agentKey);
            Files.createDirectories(dir);
            // 用"接法"而不是 agentKey 做分派：接入第四个 Agent 时只要它的行为
            // 属于已有三族之一，就只是加一段配置，不用改这里。
            Map<String, String> env = switch (adapters().flavorOf(agentKey)) {
                case CLAUDE -> claudeEnv(dir, model);
                case CODEX -> codexEnv(dir, model);
                case OPENCODE -> opencodeEnv(dir, model);
                case NONE -> {
                    log.warn("Agent [{}] 未配置中转接法，按原生模式运行", agentKey);
                    yield Map.of();
                }
            };
            if (env.isEmpty()) {
                return new Applied(false, null, Map.of());
            }
            log.info("Agent [{}] 已切入中转 {} 模型 {}（配置目录 {}）", agentKey, providerKey, model, dir);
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
        // Anthropic 服务端；走中转时那个检查根本不可用，结果是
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
        // 走 magpie 这类本地网关时它不校验 key，但 Claude Code 要求这个变量非空，
        // 否则会走交互式登录流程把自己挂住。所以填一个占位值。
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
        // 上游提供 Responses API（DeepSeek 没有、magpie 也没有）。留空让 Codex 自己协商，
        // 实测两种后端都能正常工作。
        Files.writeString(dir.resolve("config.toml"), """
                model = "%s"
                model_provider = "%s"

                [model_providers.%s]
                name = "%s"
                base_url = "%s"
                env_key = "%s"
                """.formatted(model, providerKey, providerKey, providerKey, openaiBaseUrl, apiKeyEnv),
                StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("CODEX_HOME", dir.toString());
        env.put(apiKeyEnv, apiKey);
        return env;
    }

    // -------------------------------------------------------------- OpenCode

    private Map<String, String> opencodeEnv(Path dir, String model) throws IOException {
        // OpenCode 只认自己配置里声明过的模型名，没声明就报未知模型。
        // 把清单里所有模型都声明出来，改 model 字段时才能任意切。
        // models 里也带上当前 model，防止 override 选了个不在清单里的值导致配置自相矛盾。
        StringBuilder decl = new StringBuilder();
        boolean first = true;
        for (String m : withCurrent(models, model)) {
            if (!first) {
                decl.append(",\n");
            }
            decl.append("        \"").append(m).append("\": { \"name\": \"").append(m).append("\" }");
            first = false;
        }

        Files.writeString(dir.resolve("opencode.json"), """
                {
                  "$schema": "https://opencode.ai/config.json",
                  "provider": {
                    "%s": {
                      "npm": "@ai-sdk/openai-compatible",
                      "name": "%s",
                      "options": {
                        "baseURL": "%s",
                        "apiKey": "{env:%s}"
                      },
                      "models": {
                %s
                      }
                    }
                  },
                  "model": "%s/%s"
                }
                """.formatted(providerKey, providerKey, openaiBaseUrl, apiKeyEnv, decl, providerKey, model),
                StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_CONFIG", dir.resolve("opencode.json").toString());
        env.put(apiKeyEnv, apiKey);
        return env;
    }

    /** 清单去重并确保当前模型在内；顺序保持配置里的顺序，当前模型追加到末尾。 */
    private static List<String> withCurrent(List<String> base, String current) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>(base);
        if (current != null && !current.isBlank()) {
            set.add(current.trim());
        }
        return List.copyOf(set);
    }
}
