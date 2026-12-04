package com.aihub.system.conversation;

import com.aihub.system.llm.LlmClient;
import com.aihub.system.mapper.ConversationMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 排除"刚写进去的这一条"的读历史逻辑（体检 S1 的修复）。
 *
 * <p><b>它修的是什么</b>：原来的调用顺序是
 * <pre>
 *   appendUser(...)                  // 先把用户这句话落库
 *   historyOf(sessionKey)            // 再读历史 —— 把刚写的这条也读了回来
 *   messages.add(Msg.user(text))     // 又手工加一次
 * </pre>
 * 缓存热的时候读回来的是旧快照，看不出问题；<b>进程重启后、或某个会话第一次说话时</b>
 * 读的是数据库，于是同一句话在请求里出现两次。实测模型会主动指出来：
 * "你上一句说的是「你好，随便聊一句」，连发了两次，内容一样。"
 *
 * <p>所以这里钉三件事：
 * <ol>
 *   <li>排除后不能把那一条读回来；</li>
 *   <li>排除时不能顺手少读一轮历史（要多取一条再剔）；</li>
 *   <li>不传排除 id 时行为与从前完全一致（老调用点不受影响）。</li>
 * </ol>
 */
class ConversationHistoryExcludeTest {

    private final ConversationMapper mapper = mock(ConversationMapper.class);
    private final ConversationService service = new ConversationService(mapper);

    private HubConversation conv(Long id, String sessionKey) {
        HubConversation c = new HubConversation();
        c.setId(id);
        c.setSessionKey(sessionKey);
        c.setActiveKey(sessionKey);
        c.setStatus(HubConversation.STATUS_ACTIVE);
        c.setMessageCount(0);
        return c;
    }

    private HubConversationMessage msg(Long id, String role, String content) {
        HubConversationMessage m = new HubConversationMessage();
        m.setId(id);
        m.setConversationId(1L);
        m.setRole(role);
        m.setContent(content);
        m.setImageCount(0);
        return m;
    }

    @Test
    @DisplayName("appendUserTracked 要把刚插入那条的 id 带出来")
    void appendUserTrackedReturnsMessageId() {
        when(mapper.selectActive("web:1:s1")).thenReturn(conv(1L, "web:1:s1"));
        // insertMessage 带 useGeneratedKeys，这里模拟框架回填 id
        org.mockito.Mockito.doAnswer(inv -> {
            HubConversationMessage m = inv.getArgument(0);
            m.setId(777L);
            return 1;
        }).when(mapper).insertMessage(any(HubConversationMessage.class));

        ConversationService.Appended a =
                service.appendUserTracked("web:1:s1", 1L, HubConversation.CHANNEL_WEB, null, "你好", 0);

        assertNotNull(a.conversation());
        // 没有这个 id，"排除自己"就无从谈起
        assertEquals(777L, a.messageId());
    }

    @Test
    @DisplayName("落库失败时 messageId 为 null，而不是抛异常")
    void appendUserTrackedSwallowsFailure() {
        when(mapper.selectActive(any())).thenReturn(conv(1L, "x"));
        org.mockito.Mockito.doThrow(new RuntimeException("库挂了"))
                .when(mapper).insertMessage(any(HubConversationMessage.class));

        ConversationService.Appended a = service.appendUserTracked("x", 1L, null, null, "hi", 0);

        assertNotNull(a.conversation());
        // 写失败就没有 id 可排除 —— 调用方据此知道"这轮历史是干净的，正常读"
        assertNull(a.messageId());
    }

    @Test
    @DisplayName("排除指定 id：那一条不能出现在读回的历史里")
    void excludedMessageIsDropped() {
        when(mapper.selectActive("web:1:s2")).thenReturn(conv(1L, "web:1:s2"));
        // 倒序返回：最新在下标 0（mapper 约定倒序）
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(List.of(
                msg(103L, HubConversationMessage.ROLE_USER, "刚写的这句"),
                msg(102L, HubConversationMessage.ROLE_ASSISTANT, "上一轮回答"),
                msg(101L, HubConversationMessage.ROLE_USER, "上一轮问题")));

        List<LlmClient.Msg> out = service.recentMessages("web:1:s2", 10, 103L);

        assertEquals(2, out.size(), "应当只剩两轮历史，实测：" + out.size());
        assertTrue(out.stream().noneMatch(m -> "刚写的这句".equals(m.content())),
                "刚写进去的那条又被读回来了 —— 模型会看到同一句话两遍");
    }

    @Test
    @DisplayName("排除时要多取一条，否则剔掉之后凭空少一轮历史")
    void excludesWithoutShrinkingWindow() {
        when(mapper.selectActive("web:1:s3")).thenReturn(conv(1L, "web:1:s3"));
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(List.of());

        service.recentMessages("web:1:s3", 20, 999L);

        ArgumentCaptor<Integer> limit = ArgumentCaptor.forClass(Integer.class);
        verify(mapper).selectRecentMessages(eq(1L), limit.capture());
        // 取 20 条、剔掉自己要剩 20 条 → 必须取 21
        assertEquals(21, limit.getValue());
    }

    @Test
    @DisplayName("不传排除 id 时按原样取 limit 条（老调用点行为不变）")
    void withoutExclusionAsksForExactlyLimit() {
        when(mapper.selectActive("web:1:s4")).thenReturn(conv(1L, "web:1:s4"));
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(List.of());

        service.recentMessages("web:1:s4", 20);

        verify(mapper).selectRecentMessages(eq(1L), eq(20));
        verify(mapper, never()).selectRecentMessages(eq(1L), eq(21));
    }

    @Test
    @DisplayName("排除之后开头不能是 assistant")
    void headAfterExclusionIsUser() {
        when(mapper.selectActive("web:1:s5")).thenReturn(conv(1L, "web:1:s5"));
        // 倒序：103 是被排除的 user，102 是 assistant —— 剔掉 103 后开头会变成 assistant
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(List.of(
                msg(103L, HubConversationMessage.ROLE_USER, "刚写的"),
                msg(102L, HubConversationMessage.ROLE_ASSISTANT, "更早的回答")));

        List<LlmClient.Msg> out = service.recentMessages("web:1:s5", 10, 103L);

        // 只剩 assistant 一条，且它成了开头 —— 必须被丢掉，
        // 否则某些供应商会拒绝"首条不是 user"的请求
        assertTrue(out.isEmpty(), "开头是 assistant 的历史应当整段丢掉，实际剩：" + out.size());
    }

    @Test
    @DisplayName("总共只有刚写的那一条时，历史为空 —— 不能把这句话当成历史")
    void onlyNewMessageYieldsEmptyHistory() {
        when(mapper.selectActive("web:1:s6")).thenReturn(conv(1L, "web:1:s6"));
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(List.of(
                msg(201L, HubConversationMessage.ROLE_USER, "第一句话")));

        List<LlmClient.Msg> out = service.recentMessages("web:1:s6", 20, 201L);

        assertTrue(out.isEmpty());
    }

    @Test
    @DisplayName("ConversationService.Appended 的 conversation 为 null 表示没建成对话")
    void appendedCarriesNullWhenNoConversation() {
        when(mapper.selectActive(any())).thenThrow(new RuntimeException("库挂了"));

        ConversationService.Appended a = service.appendUserTracked("x", 1L, null, null, "hi", 0);

        assertNull(a.conversation());
        assertNull(a.messageId());
        verify(mapper, never()).bumpMessage(anyLong());
    }
}
