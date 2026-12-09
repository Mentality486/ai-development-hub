package com.aihub.system.llm;

import com.aihub.system.entity.LlmProvider;
import com.aihub.system.mapper.LlmProviderMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

/**
 * 大模型调用的重试兜底。
 *
 * <p>背景：magpie 中转 oneshot 场景近三天 14% 的失败全是「连接建立即断」
 * （4-7ms 就返回错误，{@code hub_llm_usage.error} 里记录为
 * 「大模型工具轮调用失败（7ms）：null」）。这类失败重试几乎必然换到一条好连接，
 * 所以传输层异常与上游 429/5xx 自动退避重试，4xx 参数错不重试。
 *
 * <p>测试用本地 {@link HttpServer} 按脚本返回「先失败几次再成功」的响应，
 * {@link ProviderKeys} 打静态桩避开密钥解析链（页面密文要主密钥，环境变量进不了测试 JVM）。
 */
class LlmClientRetryTest {

    private static final String OK_JSON =
            "{\"choices\":[{\"message\":{\"content\":\"pong\"}}],\"model\":\"test-model\","
                    + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2}}";

    private HttpServer server;
    private MockedStatic<ProviderKeys> keys;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (keys != null) {
            keys.close();
        }
    }

    /** 起一个本地 HTTP 服务，handler 按脚本回答；清零重试退避让测试不必真等 4.5 秒。 */
    private LlmClient client(String scriptJson, AtomicInteger hits) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int n = hits.incrementAndGet();
            byte[] body = scriptJson.replace("%d", String.valueOf(n)).getBytes(StandardCharsets.UTF_8);
            // %d 占位由各测试自己决定含义，这里只是把命中次数带给脚本
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return clientAt("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private LlmClient clientAt(String baseUrl) {
        LlmProperties props = new LlmProperties();
        LlmProviderMapper mapper = Mockito.mock(LlmProviderMapper.class);
        LlmProvider p = new LlmProvider();
        p.setProviderKey("retry-test");
        p.setBaseUrl(baseUrl);
        Mockito.when(mapper.selectByKey("retry-test")).thenReturn(p);
        keys = Mockito.mockStatic(ProviderKeys.class);
        keys.when(() -> ProviderKeys.resolve(any(LlmProvider.class)))
                .thenReturn(new ProviderKeys.KeyInfo("test-key", ProviderKeys.Source.PAGE, null));
        return new LlmClient(props, new ObjectMapper(), mapper);
    }

    @Test
    @DisplayName("上游 502 两次后第三次成功：自动重试救回，共发 3 次请求")
    void retryRescuesTransientUpstream() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        // 前两次 502，第三次给出正常补全
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int n = hits.incrementAndGet();
            byte[] body = (n <= 2 ? "bad gateway" : OK_JSON).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(n <= 2 ? 502 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        LlmClient client = clientAt("http://127.0.0.1:" + server.getAddress().getPort());
        zeroDelays();

        LlmClient.Result r = client.chat("retry-test", "test-model",
                List.of(LlmClient.Msg.user("hi")), 16, 0.0);

        assertEquals("pong", r.content(), "重试后要拿到正常回答");
        assertEquals(3, hits.get(), "502 应该被重试到第三次成功");
        assertEquals("test-model", r.model());
    }

    @Test
    @DisplayName("重试耗尽仍失败：报错要带上「已重试 2 次」和最后一次的原因")
    void exhaustedRetriesCarryFullContext() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "bad gateway".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(502, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        LlmClient client = clientAt("http://127.0.0.1:" + server.getAddress().getPort());
        zeroDelays();

        LlmClient.LlmException ex = assertThrows(() ->
                client.chat("retry-test", "test-model", List.of(LlmClient.Msg.user("hi")), 16, 0.0));

        assertTrue(ex.getMessage().contains("已重试 2 次"), ex.getMessage());
        assertTrue(ex.getMessage().contains("上游返回 502"), ex.getMessage());
        assertEquals(3, hits.get(), "默认重试 2 次，共 3 次尝试");
    }

    @Test
    @DisplayName("连接被拒（端口没人听）走传输层重试，耗尽后说明连不上哪儿")
    void transportFailureIsRetriedThenExplained() throws Exception {
        int deadPort;
        try (ServerSocket s = new ServerSocket(0)) {
            deadPort = s.getLocalPort();
        }
        LlmClient client = clientAt("http://127.0.0.1:" + deadPort);
        zeroDelays();

        LlmClient.LlmException ex = assertThrows(() ->
                client.chat("retry-test", "test-model", List.of(LlmClient.Msg.user("hi")), 16, 0.0));

        assertTrue(ex.getMessage().contains("已重试 2 次"), ex.getMessage());
        assertTrue(ex.getMessage().contains("连不上"), ex.getMessage());
        assertTrue(ex.getMessage().contains(String.valueOf(deadPort)), ex.getMessage());
    }

    @Test
    @DisplayName("400 参数错不重试：重试也是白烧，只发 1 次请求")
    void clientErrorsAreNotRetried() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"error\":{\"message\":\"The supported API model names are deepseek-flash\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        LlmClient client = clientAt("http://127.0.0.1:" + server.getAddress().getPort());
        zeroDelays();

        LlmClient.LlmException ex = assertThrows(() ->
                client.chat("retry-test", "test-model", List.of(LlmClient.Msg.user("hi")), 16, 0.0));

        assertTrue(ex.getMessage().contains("大模型调用返回 400"), ex.getMessage());
        assertTrue(ex.getMessage().contains("deepseek-flash"), "上游原文要透出来：" + ex.getMessage());
        assertEquals(1, hits.get(), "4xx 是参数/模型名问题，重试也是白烧");
    }

    @Test
    @DisplayName("流式调用：连接阶段的 502 自动重试，第二次起正常收流")
    void streamRetryConnectsBeforeFirstByte() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int n = hits.incrementAndGet();
            if (n == 1) {
                byte[] body = "bad gateway".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(502, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"he\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"y\"}}]}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        LlmClient client = clientAt("http://127.0.0.1:" + server.getAddress().getPort());
        zeroDelays();

        StringBuilder seen = new StringBuilder();
        LlmClient.Result r = client.chatStream("retry-test", "test-model",
                List.of(LlmClient.Msg.user("hi")), 16, 0.0, seen::append);

        assertEquals("hey", r.content());
        assertEquals("hey", seen.toString(), "增量要推给 onDelta");
        assertEquals(2, hits.get(), "连接阶段的 502 应该被重试一次");
    }

    @Test
    @DisplayName("429 限流也算可重试：requireOk 把它标成 TransientUpstream")
    void tooManyRequestsIsRetryable() throws Exception {
        // TransientUpstream 是私有内部类，只能看类名
        var invocation = LlmClient.class.getDeclaredMethod("requireOk", String.class, int.class, String.class);
        invocation.setAccessible(true);
        RuntimeException thrown = null;
        try {
            invocation.invoke(null, "大模型调用", 429, "rate limited");
        } catch (java.lang.reflect.InvocationTargetException e) {
            thrown = (RuntimeException) e.getCause();
        }
        assertEquals("TransientUpstream", thrown.getClass().getSimpleName(),
                "429 必须走重试而不是直接失败：" + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("上游返回 429"), thrown.getMessage());

        // 对照：400 是 LlmException，直接失败
        thrown = null;
        try {
            invocation.invoke(null, "大模型调用", 400, "bad request");
        } catch (java.lang.reflect.InvocationTargetException e) {
            thrown = (RuntimeException) e.getCause();
        }
        assertInstanceOf(LlmClient.LlmException.class, thrown, "400 不能被标成可重试");
        assertTrue(thrown.getMessage().contains("大模型调用返回 400"), thrown.getMessage());
    }

    /** 把退避清零（数组内容可变），测试里的重试路径不必真睡 4.5 秒。 */
    private void zeroDelays() {
        LlmClient.RETRY_DELAYS_MS[0] = 0;
        LlmClient.RETRY_DELAYS_MS[1] = 0;
    }

    private static LlmClient.LlmException assertThrows(Runnable action) {
        try {
            action.run();
        } catch (LlmClient.LlmException e) {
            return e;
        } catch (RuntimeException e) {
            throw new AssertionError("抛出的不是 LlmException 而是 " + e.getClass().getName(), e);
        }
        throw new AssertionError("期望抛出 LlmException，但正常返回了");
    }
}
