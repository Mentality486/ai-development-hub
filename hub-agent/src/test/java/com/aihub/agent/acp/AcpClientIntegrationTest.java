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
            JsonNode res = client.request("session/prompt", promptParams, 120000);

            assertEquals("end_turn", res.path("stopReason").asText());

            String answer = String.join("", chunks);
            assertTrue(answer.toUpperCase().contains("PONG"), "实际回复：" + answer);
        }
    }
}
