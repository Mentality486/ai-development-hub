package com.aihub.channel.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.system.conversation.ConversationService;
import com.aihub.system.conversation.HubConversation;
import com.aihub.system.llm.CommandService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 派活/查询的往返要写进对话表。
 *
 * <p>背景（M1）：路由分支（TASK/QUERY/命令）以前只回 reply、什么都不落，
 * 模型的上下文里只有后来的「任务完成」推送，看不到用户当时的请求，
 * 也看不到自己说过的「收到，已拆成 2 步」—— 于是它会承认失忆，再把
 * 从没说过的"后续任务"编出来。这组测试钉住补上的那半边。
 */
class WeChatInboundRoutedConversationTest {

    private static final String SENDER = "o9cq80zrI0cKUi-0AcpOFYiPQKic@im.wechat";

    private final ChannelIdentityService identityService = mock(ChannelIdentityService.class);
    private final ChannelSendService sendService = mock(ChannelSendService.class);
    private final CommandService commandService = mock(CommandService.class);
    private final HubMessageMapper messageMapper = mock(HubMessageMapper.class);
    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);
    private final ChannelTaskRouter taskRouter = mock(ChannelTaskRouter.class);
    private final com.aihub.channel.mapper.ChannelUserMapper channelUserMapper =
            mock(com.aihub.channel.mapper.ChannelUserMapper.class);
    private final ConversationService conversation = mock(ConversationService.class);

    private WeChatInboundService service;

    @BeforeEach
    void setUp() {
        // 单测手工 new，ObjectProvider 与 SysUserMapper 传 null：
        // 记录器与记忆登录名是旁路，不该变成这组测试的必填项
        service = new WeChatInboundService(identityService, sendService, commandService,
                messageMapper, sessionMapper, taskRouter, channelUserMapper,
                null, null, conversation);
    }

    /** WeClaw HTTP 入口的公共准备：身份放行、不去重、回复按"无法回推"落库。 */
    private ChannelSession httpPath(String routedReply, String taskNo, Long routedProjectId,
                                    ChannelTaskRouter.Kind kind) {
        ChannelSession s = new ChannelSession();
        s.setId(7L);
        s.setChannelId(1L);
        s.setSessionKey("sk-7");
        s.setUserId(42L);
        s.setExternalUserId(SENDER);
        s.setProjectId(5L);

        var resolved = mock(ChannelIdentityService.Resolved.class);
        when(resolved.session()).thenReturn(s);
        // inferred=true：HTTP 模式没带发送者标识，走 recordSkipped，不碰真实网络
        when(resolved.inferred()).thenReturn(true);
        when(identityService.resolve(anyString(), anyString())).thenReturn(resolved);
        when(messageMapper.countByExternalId(anyLong(), anyString())).thenReturn(0);
        when(taskRouter.route(any(), anyString()))
                .thenReturn(new ChannelTaskRouter.Routed(kind, routedReply, taskNo, routedProjectId));
        when(conversation.appendUserTracked(any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ConversationService.Appended(new HubConversation(), 11L));
        return s;
    }

    @Test
    @DisplayName("派活往返：用户请求与确认回复都进对话表")
    void routedExchangeLandsInConversation() {
        String reply = "收到，已拆成 2 步，交给 claude-code 执行。任务号 TASK-10125，完成后我把结果发给你。";
        httpPath(reply, "TASK-10125", 3L, ChannelTaskRouter.Kind.TASK);

        WeChatInboundService.Handled h = service.handle("wechat", SENDER, "msg-1", "在 pms 里修一下登录超时");

        assertEquals(reply, h.reply(), "路由回复原样返回");

        // 用户那句：带路由认出来的项目（3），不是会话上锚的 5
        verify(conversation).appendUserTracked(eq("sk-7"), eq(42L),
                eq(HubConversation.CHANNEL_WECHAT), eq(3L), eq("在 pms 里修一下登录超时"), eq(0));
        // 小明那句：确认回复也落库，完成推送才有上下文可接
        verify(conversation).appendAssistant(any(HubConversation.class), eq(reply), eq(0), eq(0));
    }

    @Test
    @DisplayName("路由没认出项目时，退回会话上锚定的项目")
    void nullProjectFallsBackToSessionProject() {
        httpPath("要干活，但你名下能看见的项目有哪些，告诉我哪个。", null, null,
                ChannelTaskRouter.Kind.QUERY);

        service.handle("wechat", SENDER, "msg-2", "修一下那个登录问题");

        verify(conversation).appendUserTracked(eq("sk-7"), eq(42L),
                eq(HubConversation.CHANNEL_WECHAT), eq(5L), eq("修一下那个登录问题"), eq(0));
    }

    @Test
    @DisplayName("对话写失败不能连累派活回复（更不能回滚刚建好的任务）")
    void conversationFailureDoesNotKillReply() {
        String reply = "收到，已拆成 1 步。任务号 TASK-10126，完成后我把结果发给你。";
        httpPath(reply, "TASK-10126", null, ChannelTaskRouter.Kind.TASK);
        when(conversation.appendUserTracked(any(), any(), any(), any(), any(), anyInt()))
                .thenThrow(new RuntimeException("db down"));

        WeChatInboundService.Handled h = service.handle("wechat", SENDER, "msg-3", "pms 加个导出按钮");

        assertEquals(reply, h.reply(), "任务照派、回复照回");
        assertNotNull(h.reply());
        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("聊天分支不在这里记：chatOnceFor 内部已经记过，重复记一句话送模型两遍")
    void chatBranchDoesNotDoubleRecord() {
        httpPath(null, null, null, ChannelTaskRouter.Kind.CHAT);
        when(commandService.chatOnceFor(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("你好。");

        service.handle("wechat", SENDER, "msg-4", "你好");

        verify(conversation, never()).appendUserTracked(any(), any(), any(), any(), any(), anyInt());
        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
    }
}
