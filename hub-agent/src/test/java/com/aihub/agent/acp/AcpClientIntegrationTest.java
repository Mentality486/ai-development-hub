package com.aihub.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ACP 客户端集成测试。
 *
 * <p>这些用例会真实拉起 OpenCode 的 ACP 子进程，属于集成测试而非纯单元测试，
 * 因为 ACP 的价值全在"真的能通"上——用 mock 验证自己写的 JSON 拼装没有意义。
 * 若 OpenCode 未安装，用例自动跳过而不是失败。
 */
class AcpClientIntegrationTest {

    private static final String OPENCODE = "/home/wangchong/.npm-global/bin/opencode";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private boolean available() {
        return java.nio.file.Files.isExecutable(java.nio.file.Paths.get(OPENCODE));
    }

    @Test
    void initialize_returnsProtocolVersionAndAgentInfo() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(available(), "OpenCode 未安装，跳过");
        try (AcpClient client = new AcpClient(OPENCODE + " acp", null, 30000)) {
            client.start();
            JsonNode res = client.initialize();
            assertEquals(1, res.path("protocolVersion").asInt());
            assertEquals("OpenCode", res.path("agentInfo").path("name").asText());
            assertNotNull(res.path("agentInfo").path("version").asText());
        }
    }

    @Test
    void sessionAndPrompt_producesRealAnswer() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(available(), "OpenCode 未安装，跳过");
        List<String> chunks = new CopyOnWriteArrayList<>();
        try (AcpClient client = new AcpClient(OPENCODE + " acp", null, 30000)) {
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
            newParams.put("cwd", "/home/wangchong/ai-hub/worktrees");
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
            assertTrue(res.path("usage").path("outputTokens").asInt() > 0, "应有 token 消耗");
            String joined = String.join("", chunks);
            assertTrue(joined.contains("PONG"), "Agent 应真实返回 PONG，实际收到: " + joined);
        }
    }

    @Test
    void request_rejectsUnknownMethodWithError() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(available(), "OpenCode 未安装，跳过");
        try (AcpClient client = new AcpClient(OPENCODE + " acp", null, 30000)) {
            client.start();
            client.initialize();
            // 未知方法应抛异常而不是永久挂住
            assertThrows(AcpClient.AcpException.class,
                    () -> client.request("no/such/method", MAPPER.createObjectNode(), 8000));
        }
    }
}
