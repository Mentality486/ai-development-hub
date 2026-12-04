package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.system.conversation.ConversationService;
import com.aihub.system.conversation.HubConversation;
import com.aihub.task.event.TaskOutcomeEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务结果回报：既要发到微信，也要写回 LLM 对话上下文。
 *
 * <p>这个类的存在是因为体检抓到的 S4 —— 任务跑完只发微信、不写上下文，
 * 于是用户下一句问"TASK-10018 改了哪些文件"，小明答
 * 「我这边没有 TASK-10018 的记录」。它没说谎：在它的上下文里这个任务
 * 从来没发生过。一条不断的话被切成了两半。
 *
 * <p>所以这里盯三件事：
 * <ol>
 *   <li>写回**真的发生了**（不是"发送成功就算完"）；</li>
 *   <li>写回排在发送**之前** —— 反过来的话，发送失败时两头落空；</li>
 *   <li>写回失败**不能**连累发送（用户至少还能收到微信）。</li>
 * </ol>
 */
class TaskOutcomeNotifierTest {

    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);
    private final HubChannelMapper channelMapper = mock(HubChannelMapper.class);
    private final ChannelCredentialMapper credentialMapper = mock(ChannelCredentialMapper.class);
    private final ChannelSendService sendService = mock(ChannelSendService.class);
    private final ConversationService conversation = mock(ConversationService.class);

    private final TaskOutcomeNotifier notifier =
            new TaskOutcomeNotifier(sessionMapper, channelMapper, credentialMapper, sendService,
                    conversation, new WebTaskLink());

    private static final String SESSION_KEY = "4f2a9c1e8b7d6a5f4c3e2b1a0f9e8d7c6b5a4f3e";
    private static final String EXTERNAL_USER = "o9cq80zrI0cKUi-0AcpOFYiPQKic@im.wechat";

    @BeforeEach
    void setUp() {
        HubChannel channel = new HubChannel();
        channel.setId(1L);
        channel.setChannelKey("wechat");
        channel.setTransport(HubChannel.TRANSPORT_WECLAW);
        when(channelMapper.selectById(1L)).thenReturn(channel);
        // 网关模式：recordOutbound 要被调用，返回什么都行
        when(sendService.sendText(any(), anyString(), anyString()))
                .thenReturn(new ChannelSendService.SendResult(true, false, null, null));
    }

    private ChannelSession session(Long id, String sessionKey) {
        ChannelSession s = new ChannelSession();
        s.setId(id);
        s.setChannelId(1L);
        s.setSessionKey(sessionKey);
        s.setExternalUserId(EXTERNAL_USER);
        s.setUserId(5L);
        return s;
    }

    private TaskOutcomeEvent success(Long conversationId) {
        return new TaskOutcomeEvent(18L, "TASK-10018", "给登录接口加上参数校验",
                "SUCCESS", "编译通过，测试 12 条全过，改动文件 3 个", null,
                conversationId, "Claude Code");
    }

    @Test
    @DisplayName("任务成功：结果要写回 LLM 对话上下文，不能只发微信")
    void writesOutcomeIntoConversation() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));

        notifier.onTaskOutcome(success(2L));

        verify(conversation).appendAssistant(any(HubConversation.class), anyString(), eq(0), eq(0));
    }

    @Test
    @DisplayName("写回的内容要能让人一眼看到任务号，否则模型照样找不到")
    void recordedTextCarriesTaskNo() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));

        notifier.onTaskOutcome(success(2L));

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(conversation).appendAssistant(any(HubConversation.class), text.capture(), anyInt(), anyInt());
        // 任务号是用户和模型之间的唯一锚点：没有它，下一轮"那个任务怎么样了"就无从对应
        assertTrue(text.getValue().contains("TASK-10018"), "写回内容缺少任务号：" + text.getValue());
        assertTrue(text.getValue().contains("已完成"), "写回内容缺少结论：" + text.getValue());
    }

    @Test
    @DisplayName("先写回、再发送 —— 反了的话发送失败就两头落空")
    void writesBeforeSending() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));

        notifier.onTaskOutcome(success(2L));

        InOrder order = inOrder(conversation, sendService);
        order.verify(conversation).appendAssistant(any(HubConversation.class), anyString(), anyInt(), anyInt());
        order.verify(sendService).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("写回失败不能连累发送 —— 用户至少还能收到微信")
    void writeFailureStillSends() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));
        org.mockito.Mockito.doThrow(new RuntimeException("库挂了"))
                .when(conversation).appendAssistant(any(HubConversation.class), anyString(), anyInt(), anyInt());

        notifier.onTaskOutcome(success(2L));

        verify(sendService).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("没接上上下文服务（老构造器）时照常发送，不许 NPE")
    void worksWithoutConversationService() {
        TaskOutcomeNotifier old = new TaskOutcomeNotifier(
                sessionMapper, channelMapper, credentialMapper, sendService);
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));

        old.onTaskOutcome(success(2L));

        verify(sendService).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("会话没有 sessionKey 时不写回，但发送照旧")
    void noSessionKeySkipsWriteButSends() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, null));

        notifier.onTaskOutcome(success(2L));

        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
        verify(sendService).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("从未对话过的会话不硬开一条空对话")
    void neverConversedDoesNotOpenEmptyConversation() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        // openActive 造不出对话（openActive 内部失败时返回 null）
        when(conversation.openActive(anyString(), any(), any())).thenReturn(null);

        notifier.onTaskOutcome(success(2L));

        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
        verify(sendService).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("Web 端建的任务没有渠道会话，什么都不做")
    void webTaskIsIgnored() {
        notifier.onTaskOutcome(success(null));

        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
        verify(sendService, never()).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("失败任务的原因要原样带进上下文，不能只说「失败了」")
    void failureReasonIsRecorded() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));
        TaskOutcomeEvent failed = new TaskOutcomeEvent(19L, "TASK-10019", "改 pms 的启动类",
                "FAILED", null, "编译验收未通过：[ERROR] COMPILATION ERROR", 2L, "Codex");

        notifier.onTaskOutcome(failed);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(conversation).appendAssistant(any(HubConversation.class), text.capture(), anyInt(), anyInt());
        assertTrue(text.getValue().contains("COMPILATION ERROR"),
                "写回内容丢了失败原因，下一轮模型只能瞎猜：" + text.getValue());
    }

    @Test
    @DisplayName("会话本身查不到时不要炸，也不要假装发了")
    void missingSessionIsSafe() {
        when(sessionMapper.selectById(2L)).thenReturn(null);

        notifier.onTaskOutcome(success(2L));

        verify(sendService, never()).sendText(any(), anyString(), anyString());
        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
    }

    private HubConversation conv(Long id) {
        HubConversation c = new HubConversation();
        c.setId(id);
        c.setSessionKey(SESSION_KEY);
        c.setActiveKey(SESSION_KEY);
        c.setStatus(HubConversation.STATUS_ACTIVE);
        assertNotNull(c.getId());
        return c;
    }

    @Test
    @DisplayName("上下文用的 sessionKey 必须来自会话本身，不能拿外部用户标识顶上")
    void usesSessionKeyNotExternalUserId() {
        when(sessionMapper.selectById(2L)).thenReturn(session(2L, SESSION_KEY));
        when(conversation.openActive(anyString(), any(), any())).thenReturn(conv(23L));

        notifier.onTaskOutcome(success(2L));

        // 这两者一旦混用，任务结果会写进另一条对话，
        // 表现为"任务结果出现在别人的聊天里"或干脆读不到。
        verify(conversation).openActive(eq(SESSION_KEY), eq(5L), anyString());
    }
}
