package com.aihub.system.llm;

import com.aihub.system.conversation.ConversationService;
import com.aihub.system.conversation.HubConversation;
import com.aihub.system.identity.IdentityService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户这句话在发给模型的请求里<b>只能出现一次</b>（体检 S1 的修复）。
 *
 * <p><b>原来的写法为什么必然重复</b>：
 * {@code appendUser} 先把这句话写进库，紧接着 {@code historyOf} 从库里读历史，
 * 于是刚写的那条又被读了回来，代码后面还有一行 {@code messages.add(Msg.user(text))}。
 * 缓存热的时候读的是内存快照（不含刚写的那条），所以看不出问题；
 * <b>进程重启后的第一句、或某个会话第一次说话时</b>读的是数据库 ——
 * 同一句话在请求里出现两次。实测模型会主动指出来：
 * "你上一句说的是「你好，随便聊一句」，连发了两次，内容一样。"
 *
 * <p>这条缺陷极容易被误判成"模型幻觉"：库里的记录只有一条，
 * 看库看日志都正常，只有把真正发给模型的 messages 数组打出来才看得见。
 * 所以这个用例直接盯住那个数组。
 */
class CommandServiceNoDuplicateTest {

    private final LlmClient llmClient = mock(LlmClient.class);
    private final IdentityService identityService = mock(IdentityService.class);
    private final LlmUsageRecorder usageRecorder = mock(LlmUsageRecorder.class);
    private final ConversationService conversation = mock(ConversationService.class);

    /** 5 参构造器：memoryWriter 传 null，于是 settle 直接跳过，不影响这轮请求。 */
    private final CommandService service =
            new CommandService(llmClient, identityService, usageRecorder, conversation, null);

    private static final String SESSION_KEY = "web:1:dupe";
    private static final String TEXT = "你好，随便聊一句";
    private static final long NEW_MESSAGE_ID = 500L;

    private void prepare() {
        HubConversation conv = new HubConversation();
        conv.setId(23L);
        conv.setSessionKey(SESSION_KEY);
        conv.setActiveKey(SESSION_KEY);
        conv.setStatus(HubConversation.STATUS_ACTIVE);

        when(conversation.appendUserTracked(any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ConversationService.Appended(conv, NEW_MESSAGE_ID));

        // 【关键】这个桩件必须按 excludeMessageId 是否等于刚插入的 id 分两种答案，
        // 才能如实模拟库的真实行为：
        //   没排除 → 刚写进去的这句会被读回来，于是请求里出现两份（原缺陷）；
        //   排除对了 → 它被剔掉，只剩历史。
        // 如果不管传什么都返回"不含当前这句"，未修复的代码同样能通过，
        // 这个用例就成了摆设 —— 本项目在 SQL 列名守卫上踩过一次这个坑：
        // 一个抓不到目标缺陷的守卫比没有守卫更糟，它给的是"已经防住了"的错觉。
        when(conversation.recentMessages(eq(SESSION_KEY), anyInt(), anyLong()))
                .thenAnswer(inv -> {
                    long exclude = inv.getArgument(2);
                    if (exclude == NEW_MESSAGE_ID) {
                        return List.of(
                                LlmClient.Msg.user("更早的一个问题"),
                                LlmClient.Msg.assistant("更早的一个回答"));
                    }
                    // 没有正确排除时，库把刚 append 的这句也一起返回
                    return List.of(
                            LlmClient.Msg.user("更早的一个问题"),
                            LlmClient.Msg.assistant("更早的一个回答"),
                            LlmClient.Msg.user(TEXT));
                });

        when(identityService.buildSystemPrompt(any(), any(), any(), any())).thenReturn("系统提示词");
        when(llmClient.chat(any(), any(), any(), any(), anyDouble()))
                .thenReturn(new LlmClient.Result("回答", "deepseek", "chat", 10, 5, 0, 1000));
    }

    @Test
    @DisplayName("非流式：用户这句话在请求里只出现一次")
    void oneShotSendsUserTextOnce() {
        prepare();

        service.chatOnceFor(1L, SESSION_KEY, "admin", null, null, TEXT);

        List<LlmClient.Msg> sent = captureMessages();
        long copies = sent.stream()
                .filter(m -> "user".equals(m.role()) && TEXT.equals(m.content()))
                .count();
        assertEquals(1, copies, "这句话被塞进了请求 " + copies + " 次，模型会以为用户发了两遍");
    }

    @Test
    @DisplayName("非流式：请求里最后一条必须是用户这句话")
    void lastMessageIsCurrentUserText() {
        prepare();

        service.chatOnceFor(1L, SESSION_KEY, "admin", null, null, TEXT);

        List<LlmClient.Msg> sent = captureMessages();
        LlmClient.Msg last = sent.get(sent.size() - 1);
        assertEquals("user", last.role());
        assertEquals(TEXT, last.content());
    }

    @Test
    @DisplayName("非流式：历史照常带上，不能为了去重把上下文丢了")
    void historyStillIncluded() {
        prepare();

        service.chatOnceFor(1L, SESSION_KEY, "admin", null, null, TEXT);

        List<LlmClient.Msg> sent = captureMessages();
        assertTrue(sent.stream().anyMatch(m -> "系统提示词".equals(m.content())), "缺系统提示词");
        assertTrue(sent.stream().anyMatch(m -> "更早的一个问题".equals(m.content())), "缺历史问题");
        assertTrue(sent.stream().anyMatch(m -> "更早的一个回答".equals(m.content())), "缺历史回答");
    }

    @Test
    @DisplayName("写库时要把刚插入那条的 id 交给读历史，否则排除不了")
    void passesInsertedMessageIdToHistory() {
        prepare();

        service.chatOnceFor(1L, SESSION_KEY, "admin", null, null, TEXT);

        // 这是修复的核心：不把这个 id 传下去，"排除自己"根本无从谈起
        verify(conversation).recentMessages(eq(SESSION_KEY), anyInt(), eq(NEW_MESSAGE_ID));
    }

    @Test
    @DisplayName("带图片的模式同样只能出现一次")
    void withImagesSendsUserTextOnce() {
        prepare();
        when(llmClient.chat(any(), any(), any(), any(), anyDouble()))
                .thenReturn(new LlmClient.Result("看到了", "deepseek", "chat", 10, 5, 0, 1000));

        service.chatOnceWithImagesFor(1L, SESSION_KEY, "admin", null, null, TEXT,
                List.of("data:image/jpeg;base64,AAAAAAAA"));

        List<LlmClient.Msg> sent = captureMessages();
        long copies = sent.stream()
                .filter(m -> "user".equals(m.role()) && TEXT.equals(m.content()))
                .count();
        assertEquals(1, copies, "带图模式同样重复了 " + copies + " 次");
        // 图片必须挂在当前这句上，不能挂到历史里的某一条上
        assertTrue(sent.stream().anyMatch(m -> m.hasImages() && TEXT.equals(m.content())),
                "图片没有挂到当前这条用户消息上");
    }

    @SuppressWarnings("unchecked")
    private List<LlmClient.Msg> captureMessages() {
        ArgumentCaptor<List<LlmClient.Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(llmClient).chat(any(), any(), captor.capture(), any(), anyDouble());
        return captor.getValue();
    }
}
