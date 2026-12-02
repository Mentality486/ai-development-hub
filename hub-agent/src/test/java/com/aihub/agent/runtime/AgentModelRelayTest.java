package com.aihub.agent.runtime;

import com.aihub.common.HubPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型中转的模型解析规则与"换供应商"能力。
 *
 * <p>这个测试盯着两个曾经真实存在的缺陷：
 * <ol>
 *   <li>模型是全局常量，三个 Agent 只能共用一个，页面上改不动也不生效。
 *       修复的关键是"override 优先、否则回落全局默认"这条规则。</li>
 *   <li>供应商（地址 / 密钥变量名 / provider 键）被写死在代码里，
 *       想从直连 DeepSeek 换到 magpie 网关必须改代码重新打包。
 *       修复的关键是这三项都由配置驱动。</li>
 * </ol>
 *
 * <p><b>为什么要把 aihub.home 指到临时目录</b>：这些用例会真的往
 * {@code <home>/runtime/agent-profiles/<agent>} 写配置文件。早期根目录被写死成
 * {@code /home/wangchong/ai-hub}，本机跑没问题，推到 CI（用户是 /home/runner）
 * 全线失败 —— 写配置抛 IOException、降级成原生模式，所有 {@code relayed()==true}
 * 的断言一起挂。把根目录指到临时目录之后，测试才真正与机器环境无关。
 */
class AgentModelRelayTest {

    private static Path tmpRoot;
    private static String originalHome;

    @BeforeAll
    static void redirectHome() throws IOException {
        tmpRoot = Files.createTempDirectory("aihub-relay-test");
        originalHome = System.getProperty(HubPaths.PROPERTY);
        System.setProperty(HubPaths.PROPERTY, tmpRoot.toString());
    }

    @AfterAll
    static void restoreHome() throws IOException {
        if (originalHome == null) {
            System.clearProperty(HubPaths.PROPERTY);
        } else {
            System.setProperty(HubPaths.PROPERTY, originalHome);
        }
        if (tmpRoot != null && Files.exists(tmpRoot)) {
            try (Stream<Path> walk = Files.walk(tmpRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 清理失败不影响断言结论
                    }
                });
            }
        }
    }

    private static ModelRelayProperties props(boolean enabled, String key, String model) {
        ModelRelayProperties p = new ModelRelayProperties();
        p.setEnabled(enabled);
        p.setApiKey(key);
        p.setAnthropicBaseUrl("https://api.deepseek.com/anthropic");
        p.setOpenaiBaseUrl("https://api.deepseek.com/v1");
        p.setModel(model);
        return p;
    }

    /** 一套走 magpie 网关的配置。模型 ID 带斜杠，这是与直连最显眼的差别。 */
    private static ModelRelayProperties magpieProps() {
        ModelRelayProperties p = new ModelRelayProperties();
        p.setEnabled(true);
        p.setApiKey("magpie-local");
        p.setAnthropicBaseUrl("http://127.0.0.1:3425");
        p.setOpenaiBaseUrl("http://127.0.0.1:3425/v1");
        p.setProviderKey("magpie");
        p.setApiKeyEnv("RELAY_API_KEY");
        p.setModel("workbuddy/deepseek-v4.1-flash");
        p.setModels(java.util.List.of("workbuddy/deepseek-v4.1-flash", "workbuddy/hy4flash-free"));
        return p;
    }

    @Test
    @DisplayName("没有 override 时用全局默认模型")
    void fallsBackToDefaultModel() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        assertEquals("deepseek-flash", relay.resolveModel(null));
        assertEquals("deepseek-flash", relay.resolveModel(""));
        assertEquals("deepseek-flash", relay.resolveModel("   "));
    }

    @Test
    @DisplayName("指定了 override 就用 override，不被全局默认覆盖")
    void overrideWins() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        assertEquals("deepseek-v4-pro", relay.resolveModel("deepseek-v4-pro"));
        // 两端空白要吃掉，否则写进 config.toml 会出现带空格的非法模型名
        assertEquals("deepseek-v4-pro", relay.resolveModel("  deepseek-v4-pro  "));
    }

    @Test
    @DisplayName("没有 key 时中转不生效，避免把空 key 注入子进程导致 Agent 报认证失败")
    void inactiveWithoutApiKey() {
        assertFalse(new AgentModelRelay(props(true, "", "deepseek-flash")).active());
        assertFalse(new AgentModelRelay(props(true, null, "deepseek-flash")).active());
        assertFalse(new AgentModelRelay(props(false, "sk-test", "deepseek-flash")).active());
        assertTrue(new AgentModelRelay(props(true, "sk-test", "deepseek-flash")).active());
    }

    @Test
    @DisplayName("中转未生效时 prepare 返回空 env 并标记 relayed=false")
    void prepareReturnsEmptyWhenInactive() {
        AgentModelRelay relay = new AgentModelRelay(props(false, "", "deepseek-flash"));
        AgentModelRelay.Applied applied = relay.prepare("opencode", null);
        assertFalse(applied.relayed());
        assertNull(applied.model());
        assertTrue(applied.env().isEmpty());
    }

    @Test
    @DisplayName("未知 Agent 回落原生模式，不抛异常拖垮执行链路")
    void unknownAgentFallsBack() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        AgentModelRelay.Applied applied = relay.prepare("some-future-agent", null);
        assertFalse(applied.relayed());
        assertTrue(applied.env().isEmpty());
    }

    @Test
    @DisplayName("providerKey / apiKeyEnv 缺省时兜底成 DeepSeek 直连的值，不会写出空字符串")
    void blankProviderFallsBackToDefaults() {
        ModelRelayProperties p = props(true, "sk-test", "deepseek-flash");
        p.setProviderKey("  ");
        p.setApiKeyEnv(null);
        AgentModelRelay relay = new AgentModelRelay(p);
        // config.toml 里 provider 键为空会生成 "[model_providers.]" 这种非法 TOML，
        // 所以必须有兜底。这里通过实际落盘内容来验证。
        AgentModelRelay.Applied applied = relay.prepare("codex", null);
        assertTrue(applied.relayed());
        try {
            String toml = Files.readString(Path.of(applied.env().get("CODEX_HOME")).resolve("config.toml"),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(toml.contains("[model_providers.deepseek]"), "provider 键应兜底为 deepseek，实际：" + toml);
            assertTrue(toml.contains("env_key = \"DEEPSEEK_API_KEY\""), "密钥变量名应兜底，实际：" + toml);
        } catch (IOException e) {
            throw new AssertionError("读取 codex 配置失败", e);
        }
    }

    @Test
    @DisplayName("换到 magpie 后，Codex 配置里的 provider 键、密钥变量名、模型名三者一起变")
    void codexConfigFollowsProvider() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        AgentModelRelay.Applied applied = relay.prepare("codex", null);
        assertTrue(applied.relayed());
        assertEquals("workbuddy/deepseek-v4.1-flash", applied.model());
        assertEquals("magpie-local", applied.env().get("RELAY_API_KEY"));
        assertFalse(applied.env().containsKey("DEEPSEEK_API_KEY"), "换了密钥变量名就不该再注入旧名字");
        try {
            String toml = Files.readString(Path.of(applied.env().get("CODEX_HOME")).resolve("config.toml"),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(toml.contains("model = \"workbuddy/deepseek-v4.1-flash\""), toml);
            assertTrue(toml.contains("model_provider = \"magpie\""), toml);
            assertTrue(toml.contains("[model_providers.magpie]"), toml);
            assertTrue(toml.contains("base_url = \"http://127.0.0.1:3425/v1\""), toml);
            assertTrue(toml.contains("env_key = \"RELAY_API_KEY\""), toml);
            // 写了 wire_api = "chat" 会让 Codex 0.172+ 直接启动失败，这条是回归防线
            assertFalse(toml.contains("wire_api"), "不能写 wire_api，否则 Codex 启动即失败：" + toml);
        } catch (IOException e) {
            throw new AssertionError("读取 codex 配置失败", e);
        }
    }

    @Test
    @DisplayName("OpenCode 的 model 要带 provider 前缀，且当前模型必须在 models 清单里")
    void opencodeModelNeedsPrefixAndDeclaration() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        // 选一个不在预置清单里的模型，验证 withCurrent 会把它补进去
        AgentModelRelay.Applied applied = relay.prepare("opencode", "group/never-stuck");
        assertTrue(applied.relayed());
        try {
            String json = Files.readString(Path.of(applied.env().get("OPENCODE_CONFIG")),
                    java.nio.charset.StandardCharsets.UTF_8);
            // 根 model 是 provider/模型，而模型自己已经带斜杠，所以这里会出现两条斜杠
            assertTrue(json.contains("\"model\": \"magpie/group/never-stuck\""), json);
            assertTrue(json.contains("\"group/never-stuck\""), "当前模型必须被声明进 models：" + json);
            // OpenCode 用 {env:变量名} 这种插值语法引用环境变量，不是直接写变量名的值
            assertTrue(json.contains("{env:RELAY_API_KEY}"), "apiKey 应引用配置里的变量名：" + json);
            assertTrue(json.contains("\"baseURL\": \"http://127.0.0.1:3425/v1\""), json);
        } catch (IOException e) {
            throw new AssertionError("读取 opencode 配置失败", e);
        }
    }

    @Test
    @DisplayName("Claude Code 的 ANTHROPIC_MODEL 与 SMALL_FAST 都指向所选模型")
    void claudeEnvUsesChosenModelForBothSlots() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        AgentModelRelay.Applied applied = relay.prepare("claude-code", null);
        assertTrue(applied.relayed());
        java.util.Map<String, String> env = applied.env();
        assertEquals("http://127.0.0.1:3425", env.get("ANTHROPIC_BASE_URL"));
        assertEquals("workbuddy/deepseek-v4.1-flash", env.get("ANTHROPIC_MODEL"));
        // 指向不存在的小模型名字会让 Claude 启动即失败，所以两处必须一致
        assertEquals(env.get("ANTHROPIC_MODEL"), env.get("ANTHROPIC_SMALL_FAST_MODEL"));
        assertTrue(env.containsKey("CLAUDE_CONFIG_DIR"));
    }

    @Test
    @DisplayName("Claude 配置里 permissions.defaultMode 必须是 default，否则 Bash 全被拒")
    void claudeSettingsKeepManualPermissionMode() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        AgentModelRelay.Applied applied = relay.prepare("claude-code", null);
        try {
            String settings = Files.readString(
                    Path.of(applied.env().get("CLAUDE_CONFIG_DIR")).resolve("settings.json"),
                    java.nio.charset.StandardCharsets.UTF_8);
            // auto 模式的安全检查跑在 Anthropic 服务端，走中转时不可用，
            // 结果是一律拒绝 —— 连 javac 都跑不了。
            assertTrue(settings.contains("\"defaultMode\": \"default\""), settings);
        } catch (IOException e) {
            throw new AssertionError("读取 claude settings 失败", e);
        }
    }

    @Test
    @DisplayName("配置文件落在 aihub.home 指定的根目录下，不再写死某台机器的绝对路径")
    void profileLivesUnderResolvedHome() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        AgentModelRelay.Applied applied = relay.prepare("claude-code", null);
        Path dir = Path.of(applied.env().get("CLAUDE_CONFIG_DIR"));
        assertTrue(dir.startsWith(tmpRoot),
                "配置目录应位于 aihub.home 下，实际：" + dir + "，根目录：" + tmpRoot);
    }
}
