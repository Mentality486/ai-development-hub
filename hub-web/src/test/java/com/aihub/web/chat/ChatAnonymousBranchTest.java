package com.aihub.web.chat;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.service.ChannelIdentityService;
import com.aihub.channel.service.WeChatInboundService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * /v1/chat/completions 的「没带 user」分支。
 *
 * <p>这个分支是 WeClaw HTTP 模式的全部流量：请求体里只有一个
 * {@code messages} 数组，没有发送者标识，所以会话归属只能由
 * {@link ChannelIdentityService} 按渠道推导。
 *
 * <p>需要钉住两件事：
 * <ol>
 *   <li><b>推导失败要如实回错</b>。原来这里是裸调用 {@code resolve(...)}，
 *       异常冒到 {@code GlobalExceptionHandler} 变成 {@code R<T>} 体 + HTTP 200。
 *       那个体里没有 {@code choices}，网关解析不出内容 —— 用户看到的是
 *       "消息发出去了但没有回复"，而日志里只有一条"渠道消息被拒"。
 *       白名单拦住是对的，但拦住的表达方式必须是网关看得懂的失败。</li>
 *   <li><b>带 user 的调用方不该被拖进渠道解析</b>。两条路径的身份来源不同：
 *       带 user 的是"自己写的调用方"（会话键由 user 决定），没带的是微信。
 *       混在一起会让自己的测试流量也去查白名单。</li>
 * </ol>
 */
class ChatAnonymousBranchTest {

    private static final ChannelIdentityService.Resolved RESOLVED = resolved();

    private static ChannelIdentityService.Resolved resolved() {
        ChannelSession s = new ChannelSession();
        s.setId(7L);
        s.setSessionKey("channel-key-7");
        s.setIdentitySource(ChannelSession.SOURCE_INFERRED);
        return new ChannelIdentityService.Resolved(s, null, "me@im.wechat", true);
    }

    private static ChatController controller(ChannelIdentityService identity,
                                             WeChatInboundService inbound) {
        var commandService = mock(com.aihub.system.llm.CommandService.class);
        var usage = mock(com.aihub.system.llm.LlmUsageRecorder.class);
        when(usage.sessionContext(anyString())).thenReturn(Map.of());
        return new ChatController(
                commandService,
                mock(com.aihub.system.identity.IdentityService.class),
                identity,
                inbound,
                usage,
                mock(com.aihub.system.conversation.ConversationService.class),
                mock(com.aihub.system.llm.ModelCatalog.class),
                mock(com.aihub.system.llm.ProviderAdminService.class),
                mock(GatewayIdentity.class),
                new GatewayToken("secret"));
    }

    /** 不带 user 字段 —— 微信那边的真实形状。 */
    private static Map<String, Object> anonymousBody(boolean stream) {
        return Map.of("model", "hub", "stream", stream,
                "messages", List.of(Map.of("role", "user", "content", "pms 里这个怎么修")));
    }

    @Test
    @DisplayName("白名单拒绝时回 403 + OpenAI 错误体，不是 200 + R 包装")
    void channelRejectionIsARealError() {
        var identity = mock(ChannelIdentityService.class);
        when(identity.resolve(any(), any())).thenThrow(new BusinessException(
                ErrorCode.CHANNEL_UNAUTHORIZED,
                "这个微信号还没有被授权使用。请管理员在「微信连接 → 白名单」里把你的微信标识加进来"));

        var resp = new MockHttpServletResponse();
        Object out = controller(identity, mock(WeChatInboundService.class))
                .completions(anonymousBody(false), "secret", null, resp);

        assertEquals(403, resp.getStatus(), "被拒必须是失败状态码");
        var err = (Map<?, ?>) ((Map<?, ?>) out).get("error");
        assertEquals("channel_unauthorized", err.get("code"));
        assertEquals("invalid_request_error", err.get("type"));
        assertTrue(String.valueOf(err.get("message")).contains("白名单"),
                "错误信息要告诉人下一步去哪做，而不是只说不行");
    }

    @Test
    @DisplayName("渠道解析成功时走微信完整链路，会话键取自渠道")
    void anonymousGoesThroughTheChannelChain() {
        var identity = mock(ChannelIdentityService.class);
        when(identity.resolve(any(), any())).thenReturn(RESOLVED);
        var inbound = mock(WeChatInboundService.class);
        when(inbound.handle(any(), any(), any(), anyString(), any()))
                .thenReturn(new WeChatInboundService.Handled(false, false, "收到", "channel-key-7", true, null));

        var resp = new MockHttpServletResponse();
        Object out = controller(identity, inbound)
                .completions(anonymousBody(false), "secret", null, resp);

        assertEquals(200, resp.getStatus());
        var m = (Map<?, ?>) out;
        var choices = (List<?>) m.get("choices");
        var message = (Map<?, ?>) ((Map<?, ?>) choices.get(0)).get("message");
        assertEquals("收到", message.get("content"));
    }

    @Test
    @DisplayName("带 user 的调用方不查渠道白名单 —— 两条身份路径不混")
    void identifiedCallerSkipsChannelResolution() {
        var identity = mock(ChannelIdentityService.class);
        var commandService = mock(com.aihub.system.llm.CommandService.class);
        when(commandService.chatOnceFor(any(), anyString(), any(), any(), any(), anyString(), any()))
                .thenReturn("hi");
        var usage = mock(com.aihub.system.llm.LlmUsageRecorder.class);
        when(usage.sessionContext(anyString())).thenReturn(Map.of());

        var controller = new ChatController(
                commandService,
                mock(com.aihub.system.identity.IdentityService.class),
                identity,
                mock(WeChatInboundService.class),
                usage,
                mock(com.aihub.system.conversation.ConversationService.class),
                mock(com.aihub.system.llm.ModelCatalog.class),
                mock(com.aihub.system.llm.ProviderAdminService.class),
                mock(GatewayIdentity.class),
                new GatewayToken("secret"));

        var body = Map.<String, Object>of("model", "hub", "stream", false, "user", "tester",
                "messages", List.of(Map.of("role", "user", "content", "你好")));
        var resp = new MockHttpServletResponse();
        controller.completions(body, "secret", null, resp);

        assertEquals(200, resp.getStatus());
        verify(identity, never()).resolve(any(), any());
        verify(commandService).chatOnceFor(any(), eq("openai:tester"), any(), any(), any(),
                eq("你好"), any());
    }
}
