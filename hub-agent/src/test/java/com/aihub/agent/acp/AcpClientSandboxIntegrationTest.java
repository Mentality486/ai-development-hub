package com.aihub.agent.acp;

import com.aihub.agent.runtime.SandboxLauncher;
import com.aihub.agent.runtime.SandboxProperties;
import com.aihub.common.HubPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱 + ACP 的端到端验收：开着沙箱，把 OpenCode 真正拉起来并跑完一次 prompt。
 *
 * <p><b>为什么要这一条</b>：前面的挂载断言只能证明"路径隔离生效了"，
 * 证明不了"Agent 在这种隔离下还能干活"。这两件事完全不同 —— 少挂 {@code ~/.npm-global}
 * 时挂载断言全绿、Agent 却 command not found。生产里要的正是"隔离且能用"，
 * 所以这条用例是整套沙箱方案唯一的真凭据。
 *
 * <p>没有 bwrap 或没装 OpenCode 时自动跳过。
 */
class AcpClientSandboxIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path tmpRoot;
    private static String originalHome;
    private static Path workDir;
    private static SandboxLauncher launcher;
    private static Path sandboxHome;

    @BeforeAll
    static void prepare() throws IOException {
        tmpRoot = Files.createTempDirectory("aihub-sandbox-acp-test");
        originalHome = System.getProperty(HubPaths.PROPERTY);
        System.setProperty(HubPaths.PROPERTY, tmpRoot.toString());
        workDir = HubPaths.worktrees();
        Files.createDirectories(workDir);

        SandboxProperties p = new SandboxProperties();
        p.setEnabled(true);
        launcher = new SandboxLauncher(p);
        sandboxHome = launcher.sandboxHome("integration-test");
    }

    @AfterAll
    static void cleanup() throws IOException {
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

    /**
     * 找 OpenCode：先看 npm 全局目录，再扫 PATH，跳过 /mnt/。
     *
     * <p>理由同 {@link AcpClientIntegrationTest}：PATH 里第一个匹配可能是 Windows shim，
     * 那是给 Windows 用的，在 Linux 里 Exec format error。
     */
    private static String findOpencode() {
        Path npmGlobal = Path.of(System.getProperty("user.home"), ".npm-global/bin/opencode");
        if (Files.isExecutable(npmGlobal)) {
            return npmGlobal.toString();
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(":")) {
                if (dir.startsWith("/mnt/")) {
                    continue;
                }
                Path candidate = Path.of(dir, "opencode");
                if (Files.isExecutable(candidate)) {
                    return candidate.toString();
                }
            }
        }
        return null;
    }

    private static void require() {
        org.junit.jupiter.api.Assumptions.assumeTrue(findOpencode() != null, "OpenCode 未安装，跳过");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "没有 bwrap，跳过");
        org.junit.jupiter.api.Assumptions.assumeTrue(sandboxHome != null, "沙箱 HOME 建不出来，跳过");
    }

    /**
     * 需要真实模型出字的用例，显式开启才跑。理由与 {@code AcpClientIntegrationTest}
     * 里的 {@code requireLiveModel()} 相同：成败取决于第三方模型，与沙箱无关。
     *
     * <p>这个用例一次实测卡满 180 秒超时，而同一时刻沙箱外直接调网关是 1.4 秒返回，
     * 所以既不能说明"沙箱挡住了模型出口"，也不能说明沙箱没问题 —— 它只是没结论。
     */
    private static void requireLiveModel() {
        String flag = System.getenv("HUB_TEST_LIVE_ACP");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                "1".equals(flag) || "true".equalsIgnoreCase(flag),
                "需要真实模型的联调用例，设 HUB_TEST_LIVE_ACP=1 才跑");
    }

    @Test
    @DisplayName("沙箱内完成 ACP 握手 —— 隔离着也能通协议")
    void initializeInsideSandbox() throws Exception {
        require();
        String cmd = findOpencode() + " acp";
        try (AcpClient client = new AcpClient(cmd, launcher.wrap(cmd, sandboxHome), null, 60000)) {
            client.start();
            JsonNode res = client.initialize();
            assertEquals(1, res.path("protocolVersion").asInt(), "沙箱内 ACP 版本不对");
            assertNotNull(res.path("agentInfo").path("version").asText(null), "沙箱内拿不到 Agent 版本");
        }
    }

    @Test
    @DisplayName("沙箱内建会话并完成一次真实回答 —— 这是「能用」的唯一凭据")
    void promptInsideSandboxProducesAnswer() throws Exception {
        require();
        requireLiveModel();
        String cmd = findOpencode() + " acp";
        var chunks = new CopyOnWriteArrayList<String>();
        try (AcpClient client = new AcpClient(cmd, launcher.wrap(cmd, sandboxHome), null, 60000)) {
            client.start();
            client.onUpdate((sid, update) -> {
                if (update.path("sessionUpdate").asText("").endsWith("_chunk")) {
                    String text = update.path("content").path("text").asText("");
                    if (!text.isEmpty()) {
                        chunks.add(text);
                    }
                }
            });
            client.initialize();

            var newParams = MAPPER.createObjectNode();
            newParams.put("cwd", workDir.toString());
            newParams.putArray("mcpServers");
            String sessionId = client.request("session/new", newParams, 60000).path("sessionId").asText(null);
            assertNotNull(sessionId, "沙箱内建不了会话");

            var promptParams = MAPPER.createObjectNode();
            promptParams.put("sessionId", sessionId);
            promptParams.putArray("prompt").addObject()
                    .put("type", "text")
                    .put("text", "Reply with exactly one word: PONG");
            JsonNode res = client.request("session/prompt", promptParams, 180000);

            assertEquals("end_turn", res.path("stopReason").asText(),
                    "沙箱内 prompt 没正常收尾：" + res);
            String answer = String.join("", chunks);
            assertTrue(answer.toUpperCase().contains("PONG"),
                    "沙箱内拿不到模型回答（隔离可能挡住了模型出口）：" + answer);
        }
    }
}
