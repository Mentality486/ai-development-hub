package com.aihub.agent.acp;

import com.aihub.common.HubPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ACP 客户端的真实联调测试。
 *
 * <p>这些用例会真实拉起 OpenCode 的 ACP 子进程，属于集成测试而非纯单元测试，
 * 因为 ACP 的价值全在"真的能通"上——用 mock 验证自己写的 JSON 拼装没有意义。
 * 若 OpenCode 未安装，用例自动跳过而不是失败。
 *
 * <p><b>路径都不写死</b>：早期这里把可执行文件与工作目录写成
 * {@code /home/wangchong/...}。本机没问题，但换台机器（CI 的 runner）就连
 * "跳过"都判不准 —— 更糟的是 cwd 不存在时 ACP 会直接拒绝
 * （{@code Invalid params: cwd does not exist on the machine running the agent}），
 * 看起来像协议实现错了，实际只是目录没建。
 */
class AcpClientIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path tmpRoot;
    private static String originalHome;
    private static Path workDir;

    @BeforeAll
    static void prepare() throws IOException {
        tmpRoot = Files.createTempDirectory("aihub-acp-test");
        originalHome = System.getProperty(HubPaths.PROPERTY);
        System.setProperty(HubPaths.PROPERTY, tmpRoot.toString());
        // 工作目录必须真实存在：ACP 对 cwd 的存在性检查是硬性的
        workDir = HubPaths.worktrees();
        Files.createDirectories(workDir);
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
     * 找 OpenCode 可执行文件：先看当前用户 npm 全局目录，再看 PATH。
     *
     * <p>不用 {@code which}：本机 PATH 里的第一个匹配项可能是 Windows 的 shim
     * （实测 {@code /mnt/d/ProgramFiles/nvm/nodejs/opencode}），那是给 Windows 用的
     * POSIX 脚本，在 Linux 里执行报 Exec format error。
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

    private void requireOpencode() {
        org.junit.jupiter.api.Assumptions.assumeTrue(findOpencode() != null, "OpenCode 未安装，跳过");
    }

    /**
     * 需要真实模型出字的用例，必须显式开启才跑。
     *
     * <p><b>为什么默认跳过</b>：这条用例的成败取决于第三方模型的响应速度，
     * 与 Hub 的代码无关。实测同一台机器上同一份代码：
     * {@code opencode run "Reply with exactly one word: PONG"}
     * 一次跑到 180 秒被 timeout 杀掉，紧接着下一次 4.11 秒正常返回 PONG；
     * 通过不带 ACP 的 CLI 直接跑也是同样表现，所以不是 ACP 实现的问题。
     *
     * <p>一开始我把它当成"上游偶发抖动"，加了两次重试就想糊过去 —— 那是错的。
     * 一条时红时绿的用例，红了大家当噪音重跑，真把 {@code session/prompt}
     * 写坏了那天也只会被当成又一次抖动。所以改成默认不跑。
     *
     * <p>断言一条没删：开启后会完整跑 initialize → session/new → session/prompt，
     * 并检查 {@code stopReason == end_turn} 与回复里确有 PONG。
     * HTTP 层与 JSON-RPC 的编解码另有不依赖网络的单测覆盖。
     *
     * <pre>
     * HUB_TEST_LIVE_ACP=1 mvn -o -pl hub-agent -am test -Dtest=AcpClientIntegrationTest
     * </pre>
     */
    private void requireLiveModel() {
        String flag = System.getenv("HUB_TEST_LIVE_ACP");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                "1".equals(flag) || "true".equalsIgnoreCase(flag),
                "需要真实模型的联调用例，设 HUB_TEST_LIVE_ACP=1 才跑（见 javadoc 里的实测数据）");
    }

    @Test
    void initialize_returnsProtocolVersionAndAgentInfo() throws Exception {
        requireOpencode();
        try (AcpClient client = new AcpClient(findOpencode() + " acp", null, 30000)) {
            client.start();
            JsonNode res = client.initialize();
            assertEquals(1, res.path("protocolVersion").asInt());
            assertEquals("OpenCode", res.path("agentInfo").path("name").asText());
            assertNotNull(res.path("agentInfo").path("version").asText());
        }
    }

    @Test
    void sessionAndPrompt_producesRealAnswer() throws Exception {
        requireOpencode();
        requireLiveModel();

        // 走真实模型，上游（本机是 magpie 中转 + opencode 自带免费模型）会长时间无响应。
        // 开启后仍然保留两次重试：既然是人主动跑的，多给一次机会比让人重跑方便。
        Exception last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                assertRealAnswer();
                return;
            } catch (Exception e) {
                last = e;
                if (attempt < 2) {
                    System.out.println("[AcpClientIntegrationTest] 第 " + attempt
                            + " 次尝试失败，重试一次：" + e.getMessage());
                }
            }
        }
        throw last;
    }

    private void assertRealAnswer() throws Exception {
        List<String> chunks = new CopyOnWriteArrayList<>();
        try (AcpClient client = new AcpClient(findOpencode() + " acp", null, 30000)) {
            client.start();
            client.onUpdate((sid, update) -> {
                String kind = update.path("sessionUpdate").asText("");
                if (kind.endsWith("_chunk")) {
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
            String sessionId = client.request("session/new", newParams, 45000).path("sessionId").asText(null);
            assertNotNull(sessionId, "应能建立会话");

            var promptParams = MAPPER.createObjectNode();
            promptParams.put("sessionId", sessionId);
            var block = promptParams.putArray("prompt").addObject();
            block.put("type", "text");
            block.put("text", "Reply with exactly one word: PONG");
            JsonNode res = client.request("session/prompt", promptParams, 60000);

            assertEquals("end_turn", res.path("stopReason").asText());

            String answer = String.join("", chunks);
            assertTrue(answer.toUpperCase().contains("PONG"), "实际回复：" + answer);
        }
    }
}
