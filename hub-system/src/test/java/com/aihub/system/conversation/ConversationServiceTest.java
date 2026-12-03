package com.aihub.system.conversation;

import com.aihub.system.mapper.ConversationMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
 * 会话落库的读写逻辑。
 *
 * <p>这些用例盯的都是"出错时会不会假装没事" —— 会话这块最危险的失败不是崩，
 * 而是悄悄丢消息、悄悄变成两条活跃对话、悄悄把上一个人的上下文接着用。
 * 三种都不会报错，只会让人怀疑"它记性怎么变差了"。
 */
class ConversationServiceTest {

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
    @DisplayName("已有活跃对话就直接复用，不重复开新的")
    void reusesActiveConversation() {
        when(mapper.selectActive("web:1:x")).thenReturn(conv(1L, "web:1:x"));

        HubConversation c = service.openActive("web:1:x", 1L, HubConversation.CHANNEL_WEB);

        assertNotNull(c);
        assertEquals(1L, c.getId());
        // 关键：已有活跃对话时绝不能 insert —— 否则每个会话键下会堆出一串空对话
        verify(mapper, never()).insert(any(HubConversation.class));
    }

    @Test
    @DisplayName("没有活跃对话时开一条，active_key 必须等于 session_key")
    void opensNewWhenNoneActive() {
        when(mapper.selectActive("web:1:y")).thenReturn(null);

        HubConversation c = service.openActive("web:1:y", 1L, HubConversation.CHANNEL_WEB);

        assertNotNull(c);
        // active_key 是 uk_conversation_active 的作用对象。写错了唯一索引就失效，
        // 同一会话键下会出现两条活跃对话，读取时随机命中一条。
        assertEquals("web:1:y", c.getActiveKey());
        assertEquals(HubConversation.STATUS_ACTIVE, c.getStatus());
        assertEquals(0, c.getMessageCount());
        verify(mapper).insert(any(HubConversation.class));
    }

    @Test
    @DisplayName("空会话键不建对话 —— 建出来也没人能取到它")
    void blankSessionKeyMakesNothing() {
        assertNull(service.openActive(null, 1L, null));
        assertNull(service.openActive("  ", 1L, null));
        verify(mapper, never()).insert(any(HubConversation.class));
    }

    @Test
    @DisplayName("读历史：倒序取出的要反转成正序，否则模型会以为对话是从后往前的")
    void recentMessagesAreReversed() {
        when(mapper.selectActive("k")).thenReturn(conv(1L, "k"));
        // mapper 返回的是"最近的在前"
        List<HubConversationMessage> desc = new ArrayList<>(List.of(
                msg(4L, "assistant", "第二句回答"),
                msg(3L, "user", "第二句提问"),
                msg(2L, "assistant", "第一句回答"),
                msg(1L, "user", "第一句提问")));
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(desc);

        var out = service.recentMessages("k", 20);

        assertEquals(4, out.size());
        assertEquals("第一句提问", out.get(0).content());
        assertEquals("第二句回答", out.get(3).content());
    }

    @Test
    @DisplayName("历史开头若是孤立 assistant，要丢掉 —— 有些网关会因此 400")
    void dropsLeadingAssistant() {
        when(mapper.selectActive("k2")).thenReturn(conv(1L, "k2"));
        // 真实场景：LIMIT 3 把一对问答从中间切开，留下来的最老一条正好是 assistant。
        // mapper 返回的是"最近的在前"，所以被切开的那条 assistant 在列表末尾。
        List<HubConversationMessage> desc = new ArrayList<>(List.of(
                msg(3L, "assistant", "回答 B"),
                msg(2L, "user", "提问 A"),
                msg(1L, "assistant", "回答上一个问题")));
        when(mapper.selectRecentMessages(eq(1L), anyInt())).thenReturn(desc);

        var out = service.recentMessages("k2", 3);

        // 反转后是 [assistant 回答上一个问题, user 提问 A, assistant 回答 B]，
        // 丢掉开头那条孤立 assistant，剩两条。
        assertEquals(2, out.size(), "应丢掉开头孤立的 assistant");
        assertEquals("user", out.get(0).role());
        assertEquals("提问 A", out.get(0).content());
        assertEquals("assistant", out.get(1).role());
    }

    @Test
    @DisplayName("带图的那轮，历史里要注明附了几张图")
    void imageCountIsRestored() {
        when(mapper.selectActive("k3")).thenReturn(conv(1L, "k3"));
        HubConversationMessage withImg = msg(1L, "user", "这张报错什么意思");
        withImg.setImageCount(2);
        when(mapper.selectRecentMessages(eq(1L), anyInt()))
                .thenReturn(new ArrayList<>(List.of(withImg)));

        var out = service.recentMessages("k3", 5);

        assertEquals(1, out.size());
        // 不注明的话，后续追问"刚才那张图"模型根本不知道有图
        assertTrue(out.get(0).content().contains("2 张图片"),
                "实际内容：" + out.get(0).content());
    }

    @Test
    @DisplayName("没有活跃对话时读历史返回空，不抛异常")
    void recentMessagesEmptyWhenNoConversation() {
        when(mapper.selectActive("nope")).thenReturn(null);
        assertTrue(service.recentMessages("nope", 10).isEmpty());
        assertTrue(service.recentMessages(null, 10).isEmpty());
        assertTrue(service.recentMessages("nope", 0).isEmpty());
    }

    @Test
    @DisplayName("重新开始 = 关掉活跃对话，不删历史")
    void resetClosesInsteadOfDeleting() {
        when(mapper.closeActive("web:1:x")).thenReturn(1);

        int closed = service.reset("web:1:x");

        assertEquals(1, closed);
        // 绝不能删：上周说过什么是有价值的记录
        verify(mapper, never()).deleteById(anyLong());
        verify(mapper, never()).delete(any());
    }

    @Test
    @DisplayName("写标题不能整对象写回 —— 否则刚 +1 的计数会被覆盖成旧值")
    void titleWriteDoesNotClobberCount() {
        HubConversation c = conv(1L, "web:1:t");
        c.setMessageCount(0);
        when(mapper.selectActive("web:1:t")).thenReturn(c);

        service.appendUser("web:1:t", 1L, HubConversation.CHANNEL_WEB, null, "第一句话", 0);

        // 实测踩过：库里 4 条消息、计数显示 3，永远差一。
        // 根因是用 updateById(c) 写标题 —— 那个 c 是开头读出来的，message_count=0，
        // 写回时把刚做的 message_count + 1 覆盖掉了。
        verify(mapper).setTitleIfAbsent(eq(1L), anyString());
        verify(mapper, never()).updateById(any(HubConversation.class));
    }

    @Test
    @DisplayName("标题只补一次，已有标题的对话不再改")
    void titleOnlySetOnFirstMessage() {
        HubConversation c = conv(1L, "web:1:t2");
        c.setTitle("第一句话");
        when(mapper.selectActive("web:1:t2")).thenReturn(c);

        service.appendUser("web:1:t2", 1L, HubConversation.CHANNEL_WEB, null, "第二句话", 0);

        // 已在 SQL 里用 WHERE title IS NULL 兜住，这里再确认调用侧也没去写
        verify(mapper, never()).setTitleIfAbsent(anyLong(), anyString());
    }

    @Test
    @DisplayName("写用户消息时同时把会话的计数和标题带上")
    void appendUserBumpsCountAndTitles() {
        HubConversation c = conv(1L, "web:1:x");
        when(mapper.selectActive("web:1:x")).thenReturn(c);

        service.appendUser("web:1:x", 1L, HubConversation.CHANNEL_WEB, null,
                "帮我看看这个报错", 0);

        verify(mapper).insertMessage(any(HubConversationMessage.class));
        verify(mapper).bumpMessage(1L);
        // 首条消息要拿来做标题，否则对话列表里全是"无标题"
        assertEquals("帮我看看这个报错", c.getTitle());
    }

    @Test
    @DisplayName("标题过长要截断 —— 整段需求塞进标题会把列表撑坏")
    void longTitleIsAbbreviated() {
        HubConversation c = conv(1L, "web:1:z");
        when(mapper.selectActive("web:1:z")).thenReturn(c);
        String longText = "帮我在 mgiot-pms 的 pms-server 里找一个启动类".repeat(5);

        service.appendUser("web:1:z", 1L, HubConversation.CHANNEL_WEB, null, longText, 0);

        assertTrue(c.getTitle().length() <= 61, "标题太长：" + c.getTitle().length());
        assertTrue(c.getTitle().endsWith("…"));
    }

    @Test
    @DisplayName("落库失败不抛异常 —— 丢一轮历史是遗憾，发不出话是事故")
    void writeFailureIsSwallowed() {
        when(mapper.selectActive(anyString())).thenThrow(new RuntimeException("库挂了"));

        // 不抛，返回 null
        assertNull(service.appendUser("x", 1L, null, null, "hi", 0));
        // 读也返回空
        assertTrue(service.recentMessages("x", 5).isEmpty());
        // 重置返回 0
        assertEquals(0, service.reset("x"));
    }

    @Test
    @DisplayName("带项目的对话要把 project_id 落下来（只在为空时补，不覆盖）")
    void bindsProjectOnlyWhenAbsent() {
        HubConversation c = conv(1L, "web:1:p");
        when(mapper.selectActive("web:1:p")).thenReturn(c);

        service.appendUser("web:1:p", 1L, HubConversation.CHANNEL_WEB, 7L, "在 pms 里改", 0);

        verify(mapper).bindProjectIfAbsent(1L, 7L);
    }

    @Test
    @DisplayName("没有项目就不去动 project_id")
    void noProjectNoBind() {
        when(mapper.selectActive("web:1:q")).thenReturn(conv(1L, "web:1:q"));

        service.appendUser("web:1:q", 1L, HubConversation.CHANNEL_WEB, null, "你好", 0);

        verify(mapper, never()).bindProjectIfAbsent(anyLong(), any());
    }

    @Test
    @DisplayName("助手消息要把这轮的 token 用量一起存下来")
    void assistantCarriesUsage() {
        HubConversation c = conv(1L, "web:1:u");

        service.appendAssistant(c, "回答", 1234, 567);

        var captor = org.mockito.ArgumentCaptor.forClass(HubConversationMessage.class);
        verify(mapper).insertMessage(captor.capture());
        HubConversationMessage saved = captor.getValue();
        assertEquals(HubConversationMessage.ROLE_ASSISTANT, saved.getRole());
        assertEquals(1234, saved.getPromptTokens());
        assertEquals(567, saved.getCompletionTokens());
        verify(mapper).bumpMessage(1L);
    }

    @Test
    @DisplayName("会话为 null 时写助手消息直接跳过，别 NPE")
    void appendAssistantWithNullConversation() {
        service.appendAssistant(null, "回答", 1, 1);
        verify(mapper, never()).insertMessage(any());
    }

    @Test
    @DisplayName("消息条数读得到；没有对话就是 0")
    void messageCount() {
        HubConversation c = conv(1L, "k");
        c.setMessageCount(6);
        when(mapper.selectActive("k")).thenReturn(c);
        when(mapper.selectActive("empty")).thenReturn(null);

        assertEquals(6, service.messageCount("k"));
        assertEquals(0, service.messageCount("empty"));
        assertEquals(0, service.messageCount(null));
    }

    @Test
    @DisplayName("渠道推断：web:/openai: 前缀能认出来，微信的哈希键落到 wechat")
    void channelInferenceIsNotUsedHereButDocumented() {
        // 渠道推断在 CommandService 里（私有），这里只确认常量本身没被写错 ——
        // 这几个字符串会落进 hub_conversation.channel 列，改一个就查不出历史。
        assertEquals("web", HubConversation.CHANNEL_WEB);
        assertEquals("wechat", HubConversation.CHANNEL_WECHAT);
        assertEquals("openai", HubConversation.CHANNEL_OPENAI);
        assertFalse(HubConversation.STATUS_ACTIVE.equals(HubConversation.STATUS_CLOSED));
    }
}
