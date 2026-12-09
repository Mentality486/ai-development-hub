package com.aihub.system.llm;

import com.aihub.system.conversation.ConversationService;
import com.aihub.system.conversation.HubConversation;
import com.aihub.system.identity.IdentityService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * 中枢历史与网关历史是<b>二选一</b>，不是叠加（体检 M6）。
 *
 * <p>网关（{@code /v1/chat/completions}）在请求体里塞了自己维护的一段对话。
 * 以前中枢整份丢掉，理由是"第三方传来的数组可能非常长" —— 理由成立，结论下错了：
 * 中枢这份为空时（点了「重新开始」、换了会话键、或这段对话比这条链路还早），
 * 网关那份就是唯一的一份，丢掉等于把用户前面说的话删掉。
 *
 * <p>但反过来"总是叠加"也不行，而且更糟：两边记的是同一段对话，模型会看到
 * 用户每句话各躺两遍，然后很自然地反问"你为什么重复说"。所以规则是
 * <b>中枢有就用中枢的，中枢没有才采用网关的</b>。
 *
 * <p>这两个方向各一个用例，缺一个都钉不住：
 * <ul>
 *   <li>只有"中枢有历史"的用例 → 删掉接历史那段代码，照样绿；</li>
 *   <li>只有"中枢没历史"的用例 → 改成无条件叠加，照样绿。</li>
 * </ul>
 */
class CommandServiceGatewayHistoryTest {

    private final LlmClient llmClient = mock(LlmClient.class);
    private final IdentityService identityService = mock(IdentityService.class);
    private final LlmUsageRecorder usageRecorder = mock(LlmUsageRecorder.class);
    private final ConversationService conversation = mock(ConversationService.class);

    private final CommandService service =
            new CommandService(llmClient, identityService, usageRecorder, conversation, null);

    private static final String SESSION_KEY = "openai:anonymous";
    private static final String TEXT = "合格的时候记录事项能不能不填";

    private void prepare(List<LlmClient.Msg> ownHistory) {
        HubConversation conv = new HubConversation();
        conv.setId(31L);
        conv.setSessionKey(SESSION_KEY);
        conv.setActiveKey(SESSION_KEY);
        conv.setStatus(HubConversation.STATUS_ACTIVE);

        when(conversation.appendUserTracked(any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ConversationService.Appended(conv, 900L));
        when(conversation.recentMessages(any(), anyInt(), anyLong())).thenReturn(ownHistory);
        when(identityService.buildSystemPrompt(any(), any(), any(), any())).thenReturn("系统提示词");
        when(llmClient.chat(any(), any(), any(), any(), anyDouble()))
                .thenReturn(new LlmClient.Result("回答", "deepseek", "chat", 10, 5, 0, 1000));
        when(llmClient.chatStream(any(), any(), any(), any(), anyDouble(), any()))
                .thenReturn(new LlmClient.Result("回答", "deepseek", "chat", 10, 5, 0, 1000));
    }

    private static List<LlmClient.Msg> gatewayHistory() {
        return List.of(
                LlmClient.Msg.user("我在做明景 PMS 的首样测试审批"),
                LlmClient.Msg.assistant("好的，我看到审批流有三个节点"));
    }

    @Test
    @DisplayName("中枢没有历史时，采用网关带来的那份 —— 否则用户前面说的话全没了")
    void adoptsGatewayHistoryWhenOwnIsEmpty() {
        prepare(List.of());

        service.chatOnceFor(null, SESSION_KEY, null, null, null, TEXT, gatewayHistory());

        String sent = dump(captureMessages());
        assertTrue(sent.contains("我在做明景 PMS 的首样测试审批"),
                "中枢这边是空的，网关那份就是唯一的历史，丢了就等于删掉上下文。实际：" + sent);
        assertTrue(sent.contains("我看到审批流有三个节点"), "助手那一轮也要在。实际：" + sent);
    }

    @Test
    @DisplayName("中枢自己有历史时，绝不能再叠网关那份 —— 同一段对话各躺一遍")
    void ignoresGatewayHistoryWhenOwnExists() {
        prepare(List.of(
                LlmClient.Msg.user("中枢记着的一个问题"),
                LlmClient.Msg.assistant("中枢记着的一个回答")));

        service.chatOnceFor(null, SESSION_KEY, null, null, null, TEXT, gatewayHistory());

        String sent = dump(captureMessages());
        assertTrue(sent.contains("中枢记着的一个问题"), "中枢历史必须在。实际：" + sent);
        assertFalse(sent.contains("我在做明景 PMS 的首样测试审批"),
                "中枢已经有历史了，再叠网关那份会让模型看到同一轮对话两遍，"
                        + "它会反问「你为什么重复说」。实际：" + sent);
    }

    @Test
    @DisplayName("没有网关历史时行为不变：不能因为加了这条通路就动到老路径")
    void behavesAsBeforeWithoutGatewayHistory() {
        prepare(List.of(LlmClient.Msg.user("中枢记着的一个问题")));

        service.chatOnceFor(null, SESSION_KEY, null, null, null, TEXT);

        String sent = dump(captureMessages());
        assertTrue(sent.contains("中枢记着的一个问题"), "实际：" + sent);
        assertTrue(sent.endsWith("user:" + TEXT), "最后一条必须是本轮输入。实际：" + sent);
    }

    @Test
    @DisplayName("流式那条也要能带历史 —— 网关默认就是流式，只有非流式修了等于没修")
    void streamCanCarryGatewayHistoryToo() {
        prepare(List.of());

        service.chatFor(null, SESSION_KEY, null, null, null, TEXT,
                gatewayHistory(), delta -> { });

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<LlmClient.Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(llmClient).chatStream(any(), any(), captor.capture(), any(), anyDouble(), any());
        String sent = dump(captor.getValue());
        assertTrue(sent.contains("我在做明景 PMS 的首样测试审批"),
                "网关默认走流式，这条不带就等于主路径没修。实际：" + sent);
    }

    @Test
    @DisplayName("采用之后写进缓存：下一轮不必再依赖网关")
    void remembersAdoptedHistoryForNextTurn() {
        prepare(List.of());

        service.chatOnceFor(null, SESSION_KEY, null, null, null, TEXT, gatewayHistory());

        // 第二轮：库里依然什么都没有、网关也没再带历史（模拟网关断开）。
        // 如果第一轮没把采用的那份写进缓存，这一轮就彻底失忆了。
        service.chatOnceFor(null, SESSION_KEY, null, null, null, "那不合格的时候呢");

        ArgumentCaptor<List<LlmClient.Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(llmClient, org.mockito.Mockito.times(2))
                .chat(any(), any(), captor.capture(), any(), anyDouble());
        List<List<LlmClient.Msg>> all = captor.getAllValues();
        String second = dump(all.get(all.size() - 1));
        assertTrue(second.contains("我在做明景 PMS 的首样测试审批"),
                "第一轮采用的那段历史必须留在缓存里，否则网关一断上下文就没了。实际：" + second);
    }

    private static String dump(List<LlmClient.Msg> list) {
        StringBuilder sb = new StringBuilder();
        for (LlmClient.Msg m : list) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(m.role()).append(':').append(m.content());
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private List<LlmClient.Msg> captureMessages() {
        ArgumentCaptor<List<LlmClient.Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(llmClient).chat(any(), any(), captor.capture(), any(), anyDouble());
        return captor.getValue();
    }
}
