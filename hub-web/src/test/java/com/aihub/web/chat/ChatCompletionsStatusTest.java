package com.aihub.web.chat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * /v1/chat/completions 的状态码。
 *
 * <p>修复前这里所有失败都回 200，错误只写在 body 的 error 字段里。
 * 任何按状态码判断的调用方（WeClaw 就是）都会把"口令错了"当成一次成功回复，
 * 然后把一句错误提示当成 AI 的回答发到微信里。
 *
 * <p>用 {@code MockHttpServletResponse} 断言状态码，和真实走 Spring MVC
 * 时 {@code response.setStatus} 的效果一致。
 */
class ChatCompletionsStatusTest {

    private static ChatController controller(String tokenEnv) {
        var commandService = mock(com.aihub.system.llm.CommandService.class);
        when(commandService.chatOnceFor(any(), anyString(), any(), any(), any(), anyString(), any()))
                .thenReturn("hi");
        var usage = mock(com.aihub.system.llm.LlmUsageRecorder.class);
        when(usage.sessionContext(anyString())).thenReturn(Map.of());
        return new ChatController(
                commandService,
                mock(com.aihub.system.identity.IdentityService.class),
                mock(com.aihub.channel.service.ChannelIdentityService.class),
                mock(com.aihub.channel.service.WeChatInboundService.class),
                usage,
                mock(com.aihub.system.conversation.ConversationService.class),
                mock(com.aihub.system.llm.ModelCatalog.class),
                mock(com.aihub.system.llm.ProviderAdminService.class),
                mock(GatewayIdentity.class),
                new GatewayToken(tokenEnv));
    }

    /** 带 user 字段走"自己的调用方"分支，避开需要渠道服务的匿名分支。 */
    private static Map<String, Object> body(Object userContent, boolean stream) {
        var msg = userContent == null
                ? Map.<String, Object>of("role", "system", "content", "x")
                : Map.<String, Object>of("role", "user", "content", userContent);
        return Map.of("model", "hub", "messages", List.of(msg),
                "stream", stream, "user", "tester");
    }

    @Test
    @DisplayName("没带口令回 401，不是 200")
    void missingTokenIs401() {
        var resp = new MockHttpServletResponse();
        Object out = controller("secret").completions(body("你好", false), null, null, resp);
        assertEquals(401, resp.getStatus());
        var err = (Map<?, ?>) ((Map<?, ?>) out).get("error");
        assertEquals("unauthorized", err.get("code"));
        assertEquals("invalid_request_error", err.get("type"));
    }

    @Test
    @DisplayName("口令错回 401")
    void wrongTokenIs401() {
        var resp = new MockHttpServletResponse();
        controller("secret").completions(body("你好", false), "nope", null, resp);
        assertEquals(401, resp.getStatus());
    }

    @Test
    @DisplayName("服务端没配口令时也回 401 —— fail-closed，不是敞开")
    void unconfiguredServerRejects() {
        var resp = new MockHttpServletResponse();
        controller(null).completions(body("你好", false), "", null, resp);
        assertEquals(401, resp.getStatus());
    }

    @Test
    @DisplayName("messages 里没有 user 内容回 400")
    void noUserMessageIs400() {
        var resp = new MockHttpServletResponse();
        controller("secret").completions(body(null, false), "secret", null, resp);
        assertEquals(400, resp.getStatus());
    }

    @Test
    @DisplayName("口令对、消息正常回 200，body 是 OpenAI 形状")
    void happyPathIs200() {
        var resp = new MockHttpServletResponse();
        Object out = controller("secret").completions(body("你好", false), "secret", null, resp);
        assertEquals(200, resp.getStatus());
        Map<?, ?> m = (Map<?, ?>) out;
        assertNotNull(m);
        assertEquals("chat.completion", m.get("object"));
        assertInstanceOf(List.class, m.get("choices"));
    }

    @Test
    @DisplayName("流式成功仍返回 SseEmitter 且状态 200 —— 改状态码不能弄坏流式")
    void streamIs200AndStillEmitter() {
        var resp = new MockHttpServletResponse();
        Object out = controller("secret").completions(body("你好", true), "secret", null, resp);
        assertEquals(200, resp.getStatus());
        assertInstanceOf(SseEmitter.class, out);
    }

    @Test
    @DisplayName("Bearer 头也认")
    void bearerTokenAccepted() {
        var resp = new MockHttpServletResponse();
        controller("secret").completions(body("你好", false), null, "Bearer secret", resp);
        assertEquals(200, resp.getStatus());
    }
}
