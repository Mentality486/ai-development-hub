package com.aihub.channel.service;

import com.aihub.system.conversation.ConversationService;
import com.aihub.system.conversation.HubConversation;
import com.aihub.task.event.TaskOutcomeEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 网页对话派出去的任务，结果要能回到那个对话里。
 *
 * <p><b>这是在补一条真实断掉的链</b>：实测问「DIEWEI 项目做到什么程度了」，
 * 小明正确派出 TASK-10107 并告诉用户"结果会自动回到这个对话"。
 * 任务 3 分钟后 SUCCESS，结果 3134 字躺在 {@code hub_task.result_summary} 里，
 * 但 {@code hub_task.conversation_id} 是 NULL —— 那个字段存的是
 * {@code hub_channel_session.id}（微信会话），网页对话压根没有渠道会话。
 * 于是 {@code onTaskOutcome} 第一行就 return，聊天页刷新后一个字都没有。
 *
 * <p>这条测试锁住"有 WebTaskLink 就写回、没关联就不写"两个方向 ——
 * 只有前一个方向的话，任务中心手工建的任务会被错误地写进别人的对话。
 */
class WebTaskOutcomeTest {

    private final com.aihub.channel.mapper.ChannelSessionMapper sessionMapper =
            mock(com.aihub.channel.mapper.ChannelSessionMapper.class);
    private final com.aihub.channel.mapper.HubChannelMapper channelMapper =
            mock(com.aihub.channel.mapper.HubChannelMapper.class);
    private final com.aihub.channel.mapper.ChannelCredentialMapper credentialMapper =
            mock(com.aihub.channel.mapper.ChannelCredentialMapper.class);
    private final ChannelSendService sendService = mock(ChannelSendService.class);
    private final ConversationService conversation = mock(ConversationService.class);

    private TaskOutcomeNotifier notifier(WebTaskLink link) {
        return new TaskOutcomeNotifier(sessionMapper, channelMapper, credentialMapper,
                sendService, conversation, link);
    }

    private static TaskOutcomeEvent outcome(Long conversationId) {
        return new TaskOutcomeEvent(107L, "TASK-10107", "盘点 DIEWEI 现状",
                "SUCCESS", "编译 SUCCESS；测试 SUCCESS", null, conversationId, "Claude Code");
    }

    @Test
    @DisplayName("网页对话派的任务跑完，结果写回那个对话")
    void writesBackToWebConversation() {
        WebTaskLink link = new WebTaskLink();
        link.bind(107L, "web:1:abc", 1L);
        HubConversation conv = new HubConversation();
        conv.setId(9L);
        when(conversation.openActive(eq("web:1:abc"), eq(1L), anyString())).thenReturn(conv);

        notifier(link).onTaskOutcome(outcome(null));

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(conversation).appendAssistant(eq(conv), text.capture(), anyInt(), anyInt());
        // 任务号必须出现在写回的内容里：用户下一句经常是"TASK-10107 改了哪些文件"
        org.assertj.core.api.Assertions.assertThat(text.getValue()).contains("TASK-10107");
        // 关联只能用一次，避免重复写回
        org.assertj.core.api.Assertions.assertThat(link.size()).isZero();
    }

    @Test
    @DisplayName("没有关联的任务（任务中心手工建的）不写回任何对话")
    void ignoresUnlinkedTask() {
        WebTaskLink link = new WebTaskLink();

        notifier(link).onTaskOutcome(outcome(null));

        verify(conversation, never()).appendAssistant(any(), anyString(), anyInt(), anyInt());
        verify(sendService, never()).sendText(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("微信会话的任务照旧走发送，不该额外写回网页对话")
    void wechatTaskStillSends() {
        WebTaskLink link = new WebTaskLink();
        com.aihub.channel.entity.ChannelSession s = new com.aihub.channel.entity.ChannelSession();
        s.setId(2L);
        s.setSessionKey("wx:u1");
        s.setUserId(1L);
        s.setChannelId(3L);
        when(sessionMapper.selectById(2L)).thenReturn(s);

        notifier(link).onTaskOutcome(outcome(2L));

        // 渠道 3 在测试里查不到，所以走的是"记录失败"那条分支 ——
        // 关键是它确实走到了发送环节（说明微信任务没被 WebTaskLink 那条路拦掉）。
        verify(sendService).recordOutbound(eq(2L), anyString(), any());
        // 微信这条路的上下文写回走 recordIntoContext，不该碰网页对话的链路
        verify(conversation, never()).appendAssistant(any(), anyString(), eq(0), eq(0));
    }
}
