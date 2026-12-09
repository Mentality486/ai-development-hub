package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.llm.CommandService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微信自研通道的回复投递。
 *
 * <p>这组用例是为了一个真实事故补的：回复被发给了**机器人自己**，
 * 用户那边永远收不到，而系统显示"已处理完成"。当时的错误在
 * {@code handleWithNative} 里把 {@code toUserId}（机器人自己的 ID）
 * 当成了收件人。
 *
 * <p>所以这里不用"断言布尔返回值"这种弱验证 —— 那样两种错误写法
 * 都会通过。改成起一个本地 HTTP 服务，**捕获实际发出的请求体**，
 * 断言 {@code to_user_id} 就是发消息的那个人。发错对象这件事
 * 只有这样才测得出来。
 */
class WeChatInboundServiceTest {

    private static final String BOT_ID = "fb917be66672@im.bot";
    private static final String SENDER = "o9cq80zrI0cKUi-0AcpOFYiPQKic@im.wechat";
    /** 真实 token 形态：<botId>:<28 位随机串>，长度 58。 */
    private static final String TOKEN = BOT_ID + ":060000686a8a678e3ae743bf3c1d";

    private HttpServer server;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    private final ChannelIdentityService identityService = mock(ChannelIdentityService.class);
    private final ChannelSendService sendService = mock(ChannelSendService.class);
    private final CommandService commandService = mock(CommandService.class);
    private final HubMessageMapper messageMapper = mock(HubMessageMapper.class);
    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);
    private final ChannelTaskRouter taskRouter = mock(ChannelTaskRouter.class);
    private final com.aihub.channel.mapper.ChannelUserMapper channelUserMapper =
            mock(com.aihub.channel.mapper.ChannelUserMapper.class);
    private final ChannelRejectRecorder rejectRecorder = mock(ChannelRejectRecorder.class);
    private final com.aihub.system.mapper.SysUserMapper userMapper =
            mock(com.aihub.system.mapper.SysUserMapper.class);

    private WeChatInboundService service;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ilink/bot/sendmessage", ex -> {
            lastPath.set(ex.getRequestURI().getPath());
            try (InputStream in = ex.getRequestBody()) {
                lastBody.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            byte[] resp = "{\"ret\":0,\"errmsg\":\"\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();

        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<ChannelRejectRecorder> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(rejectRecorder);
        service = new WeChatInboundService(identityService, sendService,
                commandService, messageMapper, sessionMapper, taskRouter, channelUserMapper,
                provider, userMapper);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static ChannelSession session() {
        ChannelSession s = new ChannelSession();
        s.setId(7L);
        s.setChannelId(1L);
        s.setSessionKey("sk-7");
        s.setTitle("王冲");
        // 真实会话从库里读出来时一定带着这个字段（session_key 就是靠它派生的）。
        // 早期这个辅助方法漏了它，导致"记忆按谁取"这类断言永远只能验到 null ——
        // 而 null 在测试里不报错，在生产上等于所有人的记忆混在一起。
        s.setExternalUserId(SENDER);
        return s;
    }

    /** 让入站-出站全链路走到"真的发出去"这一步。 */
    private void happyPath() {
        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(session());
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        // 默认走聊天分支：本类测的是投递，不是任务路由
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null));
        // 四参重载：带项目上下文的那条路。两参的旧重载内部委托到它，
        // 所以这里桩四参就够，且能顺带验证 userKey 确实传下去了。
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("你好。");
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);
    }

    @Test
    @DisplayName("回复发给发消息的人，不是机器人自己")
    void repliesToSenderNotSelf() {
        happyPath();

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-1", "你好", TOKEN, baseUrl(), BOT_ID);

        assertTrue(h.sent(), "应当发送成功");
        assertNull(h.error());
        assertEquals("/ilink/bot/sendmessage", lastPath.get(), "应调用 sendmessage");

        String body = lastBody.get();
        assertNotNull(body, "应当真的发出了请求");
        // 这两个断言是本用例的核心：to 是对方，from 是机器人
        assertTrue(body.contains("\"to_user_id\":\"" + SENDER + "\""),
                "收件人必须是发消息的人，实际请求体：" + body);
        assertTrue(body.contains("\"from_user_id\":\"" + BOT_ID + "\""),
                "发件人必须是机器人自己，实际请求体：" + body);
        assertFalse(body.contains("\"to_user_id\":\"" + BOT_ID + "\""),
                "绝不能把回复发回给机器人自己：" + body);
    }

    @Test
    @DisplayName("库里存着历史错误 replyTo 时，仍以本次发送者为准")
    void ignoresStaleReplyTo() {
        happyPath();
        ChannelSession stale = session();
        // 模拟历史数据：曾经把机器人自己写进了 replyTo
        stale.setReplyTo(BOT_ID);
        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(stale);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-2", "在吗", TOKEN, baseUrl(), BOT_ID);

        assertTrue(h.sent());
        assertTrue(lastBody.get().contains("\"to_user_id\":\"" + SENDER + "\""),
                "旧会话里的错误 replyTo 不能影响本次投递：" + lastBody.get());
    }

    @Test
    @DisplayName("发送失败时把真实原因带回，而不是'见服务端日志'")
    void surfacesSendFailureReason() {
        happyPath();
        server.removeContext("/ilink/bot/sendmessage");
        server.createContext("/ilink/bot/sendmessage", ex -> {
            byte[] resp = "{\"ret\":-2,\"errmsg\":\"prepare failed\"}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-3", "你好", TOKEN, baseUrl(), BOT_ID);

        assertFalse(h.sent());
        assertNotNull(h.error(), "失败必须带上原因");
        // 日志会轮转，原因必须进库/进返回值，否则事后查不到
        assertTrue(h.error().contains("prepare failed"),
                "原因要能看出是微信拒了以及为什么，实际：" + h.error());
    }

    @Test
    @DisplayName("白名单外的发送者被拒，且拒绝消息发给发送者本人")
    void rejectsUnknownSender() {
        when(identityService.resolveById(anyLong(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                        "你不在白名单里，请联系管理员添加"));

        WeChatInboundService.Handled h = service.handleWithNative(1L, "stranger@im.wechat", BOT_ID,
                "ctx-token", "msg-4", "帮我删库", TOKEN, baseUrl(), BOT_ID);

        assertFalse(h.sent());
        String body = lastBody.get();
        assertNotNull(body, "被拒也要告知对方，否则用户以为系统坏了");
        assertTrue(body.contains("\"to_user_id\":\"stranger@im.wechat\""),
                "拒绝通知要发给请求者本人：" + body);
    }

    @Test
    @DisplayName("被拒时把对方标识记下来，管理员才有地方抄")
    void recordsRejectedIdentity() {
        when(identityService.resolveById(anyLong(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                        "你不在白名单里，请联系管理员添加"));

        service.handleWithNative(1L, "stranger@im.wechat", BOT_ID,
                "ctx-token", "msg-4b", "帮我删库", TOKEN, baseUrl(), BOT_ID);

        // 这是整个"用户看不到自己标识"问题的出口：被拒的消息进不了 hub_message
        // （那条表要 session_id，被拒时还没有会话），标识只能落在这张表上。
        verify(rejectRecorder).record(eq(1L), eq("stranger@im.wechat"), eq("帮我删库"),
                contains("你不在白名单里"));
    }

    @Test
    @DisplayName("HTTP 入口（handle）被拒时也记标识")
    void recordsRejectedIdentityOnHttpPath() {
        when(identityService.resolve(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED, "不在白名单"));
        when(identityService.channelIdOf(any())).thenReturn(1L);

        service.handle("wechat", "stranger@im.wechat", "msg-x", "帮我删库");

        // 这条走的是 /v1/chat/completions 的匿名分支。它的标识通常为 null
        // （记录器会跳过），但真传进来时必须记 —— 不然同一个问题换个入口
        // 又回到"用户不知道自己标识"的死局。
        verify(rejectRecorder).record(eq(1L), eq("stranger@im.wechat"), eq("帮我删库"),
                contains("不在白名单"));
    }

    @Test
    @DisplayName("取不到渠道 ID 时跳过记录，不能让拒绝流程再挂一次")
    void skipsRecordWhenChannelUnknown() {
        when(identityService.resolve(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED, "不在白名单"));
        when(identityService.channelIdOf(any())).thenReturn(null);

        WeChatInboundService.Handled h = service.handle("wechat", "stranger@im.wechat", "msg-y", "你好");

        verify(rejectRecorder, never()).record(any(), any(), any(), any());
        assertNotNull(h.error());
    }

    @Test
    @DisplayName("被拒记录写失败也不能误报成功")
    void rejectRecordingFailureDoesNotHideRejection() {
        when(identityService.resolveById(anyLong(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED, "不在白名单"));
        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
                .when(rejectRecorder).record(anyLong(), anyString(), anyString(), anyString());

        WeChatInboundService.Handled h = service.handleWithNative(1L, "stranger@im.wechat", BOT_ID,
                "ctx-token", "msg-4c", "你好", TOKEN, baseUrl(), BOT_ID);

        // 记不下来是次要问题；把"被拒"瞒成"处理了"才是主要问题。
        assertFalse(h.sent());
        assertNotNull(h.error());
    }

    @Test
    @DisplayName("总指挥报错也要回复用户，不能静默失败")
    void repliesEvenWhenCommanderFails() {
        happyPath();
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("模型调用超时"));

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-5", "你好", TOKEN, baseUrl(), BOT_ID);

        // 需求模块四：不支持/失败必须明确告诉用户原因，不得假装成功
        assertTrue(h.sent(), "失败也要回复");
        assertNotNull(h.reply());
        assertFalse(h.reply().isBlank());
        assertTrue(lastBody.get().contains("\"to_user_id\":\"" + SENDER + "\""));
    }

    @Test
    @DisplayName("缺 token 时不发请求，直接报可操作的原因")
    void missingTokenIsActionable() {
        happyPath();

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-6", "你好", "", baseUrl(), BOT_ID);

        assertFalse(h.sent());
        assertNull(lastBody.get(), "没凭据不该发起请求");
        assertTrue(h.error().contains("扫码"),
                "要告诉用户怎么修（重新扫码），而不是只说失败：" + h.error());
    }

    @Test
    @DisplayName("凭据缺 botId 时从 token 前缀兜底解析")
    void fallsBackToBotIdFromToken() {
        happyPath();

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, null,
                "ctx-token", "msg-7", "你好", TOKEN, baseUrl(), null);

        assertTrue(h.sent(), "token 里有 botId，不该因为库字段缺失就发不出去");
        assertTrue(lastBody.get().contains("\"from_user_id\":\"" + BOT_ID + "\""),
                "兜底解析出的 botId 要作为发件人：" + lastBody.get());
    }

    @Test
    @DisplayName("重复消息不重复处理")
    void duplicateIsIgnored() {
        happyPath();
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(1);

        WeChatInboundService.Handled h = service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-8", "你好", TOKEN, baseUrl(), BOT_ID);

        assertTrue(h.duplicate());
        assertNull(lastBody.get(), "重复消息不该再发一次回复");
    }

    @Test
    @DisplayName("出站消息记录真实失败原因")
    void recordsRealFailureReason() {        happyPath();
        AtomicReference<ChannelSendService.SendResult> captured = new AtomicReference<>();
        when(sendService.recordOutbound(anyLong(), any(), any())).thenAnswer(inv -> {
            captured.set(inv.getArgument(2));
            return new HubMessage();
        });
        server.removeContext("/ilink/bot/sendmessage");
        server.createContext("/ilink/bot/sendmessage", ex -> {
            byte[] resp = "{\"ret\":-14,\"errmsg\":\"session timeout\"}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });

        service.handleWithNative(1L, SENDER, BOT_ID,
                "ctx-token", "msg-9", "你好", TOKEN, baseUrl(), BOT_ID);

        assertNotNull(captured.get(), "出站记录必须写入");
        assertFalse(captured.get().ok());
        assertTrue(captured.get().reason().contains("session timeout"),
                "库里要能查到真原因，实际：" + captured.get().reason());
    }

    @Test
    @DisplayName("带图片时走看图分支，不是纯文本对话")
    void routesImagesToVision() {
        happyPath();
        when(commandService.chatOnceWithImagesFor(any(), any(), any(), any(), any(), anyString(), any()))
                .thenReturn("图里是一个登录页。");

        var h = service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-10",
                "看图", java.util.List.of("data:image/jpeg;base64,AAA"), TOKEN, baseUrl(), BOT_ID);

        assertTrue(h.sent());
        assertEquals("图里是一个登录页。", h.reply());
        // 纯文本分支不能被调用，否则图等于白下载。
        // 断言的是实际被调用的那个重载（五参），两参的旧签名永远不该再出现在调用链里。
        verify(commandService, never()).chatOnce(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("只发了图、没打字的纯图片消息也要处理")
    void handlesImageOnlyMessage() {
        happyPath();
        when(commandService.chatOnceWithImagesFor(any(), any(), any(), any(), any(), anyString(), any()))
                .thenReturn("这是一张架构图。");

        var h = service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-11",
                "[图片]", java.util.List.of("data:image/jpeg;base64,AAA"), TOKEN, baseUrl(), BOT_ID);

        assertTrue(h.sent(), "发图不打字也要有回复，不能当成空消息丢掉");
        assertEquals("这是一张架构图。", h.reply());
    }

    @Test
    @DisplayName("图片消息不派任务 —— Agent 通道只收文本")
    void imageMessageDoesNotDispatchTask() {
        happyPath();
        when(commandService.chatOnceWithImagesFor(any(), any(), any(), any(), any(), anyString(), any()))
                .thenReturn("看到了。");

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-12",
                "帮我改一下这个界面", java.util.List.of("data:image/jpeg;base64,AAA"),
                TOKEN, baseUrl(), BOT_ID);

        // 这句文本本身命中"改一下"，但带了图就必须走对话而不是派活
        verify(taskRouter, never()).route(any(), any());
    }

    @Test
    @DisplayName("聊天要带上项目上下文 —— 否则用户下一句'那它呢'就接不上")
    void passesProjectContextToChat() {
        happyPath();
        var s = session();
        s.setProjectId(7L);
        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null, 7L));
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("嗯。");

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-13",
                "那它的登录模块在哪", TOKEN, baseUrl(), BOT_ID);

        // 三个都要验：会话键照旧、用户键<b>裸值不带前缀</b>、项目 id 透传。
        // 用户键这个断言改过一次：原本写的是 eq("wx:" + SENDER)，但生产代码
        // 刻意去掉了前缀（记忆页让人填裸值，代码加前缀就永远查不到，且不报错）。
        // 测试跟着旧行为走，就等于在锁死一个已知缺陷。
        // 第一个参数（系统账号 id）这里恰好是 null —— 这条用例的白名单成员没绑账号，
        // 正好说明"没绑账号就退回兜底身份"这条路径没有被绑账号的改动破坏。
        verify(commandService).chatOnceFor(any(), any(), eq(SENDER), eq(7L), any(), any(), any());
    }

    @Test
    @DisplayName("拿不到发送者标识时记「未主动推送」，不能记成发送失败")
    void inferredSessionIsRecordedAsSkippedNotFailed() {
        happyPath();
        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(session());
        // 这就是 WeClaw HTTP 模式的真实处境：消息进来了，但不知道是谁发的。
        when(resolved.inferred()).thenReturn(true);
        // handle(...) 走的是 resolve(channelKey, externalUserId) 而不是 resolveById
        when(identityService.resolve(eq("wechat"), any())).thenReturn(resolved);

        service.handle("wechat", null, "msg-14", "您好");

        // 关键断言：走的是 recordSkipped，不是 recordOutbound。
        // 以前这里传 null 给 recordOutbound，落库成 FAILED + "未尝试发送"，
        // 页面把它和"真的发失败了"标成同一种红 —— 用户会去查一个没坏的通道。
        verify(sendService).recordSkipped(eq(7L), eq("你好。"), contains("无法主动回推"));
        verify(sendService, never()).recordOutbound(anyLong(), any(), any());
        // 也不该真的去调发送接口
        verify(sendService, never()).sendText(any(), any(), any());
    }

    @Test
    @DisplayName("绑了系统账号的微信，要用那个人的 AI 总管，不是系统兜底的那个")
    void usesBoundUsersIdentity() {
        // 会话上记着系统账号 42：这是建会话时从白名单拍下来的。
        // 不把 42 传下去的话，所有用户共用同一个小明 ——
        // 表现是"我在网页上改了性格，微信里它还是原来那套"。
        var s = session();
        s.setUserId(42L);
        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null, null));
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("嗯。");
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-14",
                "你好", TOKEN, baseUrl(), BOT_ID);

        verify(commandService).chatOnceFor(eq(42L), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("会话上没记账号时，回查白名单 —— 事后才绑的账号也要认")
    void fallsBackToWhitelistLookupWhenSessionHasNoUser() {
        // 会话是历史快照：管理员把一个已经在用的微信绑上系统账号之后，
        // 那条老会话的 user_id 还是 null。只看快照的话，这个人以后每条消息
        // 都继续用兜底的小明，而页面上看不出任何异常。
        var s = session();
        var member = new com.aihub.channel.entity.ChannelUser();
        member.setUserId(42L);
        when(channelUserMapper.selectByExternalId(1L, SENDER)).thenReturn(member);

        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null, null));
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("嗯。");
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-15",
                "你好", TOKEN, baseUrl(), BOT_ID);

        verify(commandService).chatOnceFor(eq(42L), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("绑了账号的微信，记忆键用登录名 —— 和网页端是同一个 key")
    void memoryKeyUsesLoginNameOfBoundAccount() {
        // 这条用例锁的是跨入口失忆：网页端记的 key 是 WhoAmI.username()（如 admin），
        // 微信端如果还用 o9cq80…@im.wechat，同一个人就各记一份、互不可见。
        // 实测库里确实同时躺着 scope_key='admin' 和 scope_key='…@im.wechat' 两条，
        // 网页上说过的偏好在微信里一律不认 —— 而且没有任何报错。
        var s = session();
        s.setUserId(42L);
        var u = new com.aihub.system.entity.SysUser();
        u.setId(42L);
        u.setUsername("lizhuozhuang");
        when(userMapper.selectById(42L)).thenReturn(u);

        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null, null));
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("嗯。");
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-16",
                "你好", TOKEN, baseUrl(), BOT_ID);

        // 第二个参数是会话键，第三个才是记忆键
        verify(commandService).chatOnceFor(eq(42L), any(), eq("lizhuozhuang"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("账号查不到时退回微信标识，不能让整条消息失败")
    void memoryKeyFallsBackToExternalIdWhenAccountLookupFails() {
        // 账号被删了、或者查库抖动：这时候记忆少命中一条，
        // 但用户该收到回复 —— 宁可失忆也不能不回话。
        var s = session();
        s.setUserId(42L);
        when(userMapper.selectById(42L)).thenThrow(new RuntimeException("db down"));

        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        when(resolved.inferred()).thenReturn(false);
        when(identityService.resolveById(anyLong(), anyString())).thenReturn(resolved);
        when(taskRouter.route(any(), any()))
                .thenReturn(new ChannelTaskRouter.Routed(ChannelTaskRouter.Kind.CHAT, null, null, null));
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any())).thenReturn("嗯。");
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);

        service.handleWithNative(1L, SENDER, BOT_ID, "ctx-token", "msg-17",
                "你好", TOKEN, baseUrl(), BOT_ID);

        verify(commandService).chatOnceFor(eq(42L), any(), eq(SENDER), any(), any(), any(), any());
    }
}
