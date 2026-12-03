package com.aihub.system.llm;

import com.aihub.system.conversation.HubConversation;
import com.aihub.system.mapper.ConversationMapper;
import com.aihub.system.mapper.LlmModelOptionMapper;
import com.aihub.system.mapper.LlmUsageMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「重新开始」之后，上下文占用到底该显示什么。
 *
 * <p>这个用例盯的是一致性：界面说"已重新开始"，右栏的数字却还停在上一段对话上，
 * 用户没法判断是真清干净了还是按钮坏了。数字本身不重要，两边说的是不是同一件事才重要。
 *
 * <p>核心判据是<b>按对话而不是按会话键</b>：一个会话键下，每点一次重新开始就换一段对话。
 */
class LlmUsageRecorderForgetTest {

    private final LlmUsageMapper usageMapper = mock(LlmUsageMapper.class);
    private final LlmModelOptionMapper modelOptionMapper = mock(LlmModelOptionMapper.class);
    private final ConversationMapper conversationMapper = mock(ConversationMapper.class);
    private final LlmUsageRecorder recorder =
            new LlmUsageRecorder(usageMapper, modelOptionMapper, conversationMapper);

    private LlmClient.Result result(int prompt, int completion) {
        return new LlmClient.Result("ok", "magpie", "group/never-stuck",
                prompt, completion, 0, 120L);
    }

    /** 把"当前活跃对话"指到某个 id 上。 */
    private void active(Long id) {
        if (id == null) {
            when(conversationMapper.selectActive("web:1:x")).thenReturn(null);
            return;
        }
        HubConversation c = new HubConversation();
        c.setId(id);
        when(conversationMapper.selectActive("web:1:x")).thenReturn(c);
    }

    @Test
    @DisplayName("重新开始后换了一段对话，就不该再显示上一段的数字")
    void newConversationDoesNotInheritOldContext() {
        when(modelOptionMapper.contextWindow("magpie", "group/never-stuck")).thenReturn(1_000_000);

        active(1L);
        recorder.success(LlmUsage.SCENE_STREAM, 1L, null, "web:1:x", result(1295, 61));

        Map<String, Object> before = recorder.sessionContext("web:1:x");
        assertTrue((Boolean) before.get("known"), "刚记过就该是已知的");
        assertEquals(1295, before.get("promptTokens"));

        // 点「重新开始」：旧对话关掉，活跃换成新的一段，新对话还一次都没调过模型
        active(2L);
        recorder.forget("web:1:x");
        when(usageMapper.lastOfConversation(2L)).thenReturn(null);

        Map<String, Object> after = recorder.sessionContext("web:1:x");
        assertFalse((Boolean) after.get("known"),
                "新对话一说话都没有，显示「不知道」才对，不能继承上一段的 1295");
        assertNull(after.get("promptTokens"), "不该还留着一个旧数字");
    }

    @Test
    @DisplayName("没有活跃对话时不能沿用上一段的数字")
    void noActiveConversationMeansUnknown() {
        when(modelOptionMapper.contextWindow("magpie", "group/never-stuck")).thenReturn(1_000_000);
        active(1L);
        recorder.success(LlmUsage.SCENE_STREAM, 1L, null, "web:1:x", result(1515, 70));

        // 重新开始后：活跃对话还没建起来（新对话第一次说话时才会 openActive）
        active(null);
        when(usageMapper.lastUnboundOfSession("web:1:x")).thenReturn(null);

        Map<String, Object> after = recorder.sessionContext("web:1:x");
        assertFalse((Boolean) after.get("known"),
                "没有活跃对话就是「不知道」，绝不能回落到按会话键查出上一段的 1515");
        // 关键：必须查那个只认 conversation_id IS NULL 的版本，
        // 而不是不带条件的 lastOfSession —— 后者会把旧对话的行捞回来。
        org.mockito.Mockito.verify(usageMapper).lastUnboundOfSession("web:1:x");
        org.mockito.Mockito.verify(usageMapper, org.mockito.Mockito.never())
                .lastOfSession(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("重新开始后，老对话的账单不许被一并抹掉")
    void forgetKeepsTheLedger() {
        when(modelOptionMapper.contextWindow("magpie", "group/never-stuck")).thenReturn(1_000_000);
        when(usageMapper.lastOfConversation(1L)).thenReturn(null);
        active(1L);
        recorder.success(LlmUsage.SCENE_STREAM, 1L, null, "web:1:x", result(10, 2));
        recorder.forget("web:1:x");
        recorder.sessionContext("web:1:x");

        // 记一次 = 一次 insert；forget 之后仍是一次。
        // 如果哪天有人为了"清干净"在 reset 里补一句删除，这个用例会先亮红灯。
        org.mockito.Mockito.verify(usageMapper, org.mockito.Mockito.times(1))
                .insert(org.mockito.ArgumentMatchers.any(LlmUsage.class));
    }

    @Test
    @DisplayName("forget 传 null 不能炸")
    void forgetNullIsSafe() {
        recorder.forget(null);
    }

    @Test
    @DisplayName("用量行必须挂到具体的对话上，否则按对话的那个查询永远查不到")
    void usageIsBoundToConversation() {
        when(modelOptionMapper.contextWindow("magpie", "group/never-stuck")).thenReturn(1_000_000);
        active(7L);
        recorder.success(LlmUsage.SCENE_STREAM, 1L, 3L, "web:1:x", result(500, 20));

        org.mockito.ArgumentCaptor<LlmUsage> cap =
                org.mockito.ArgumentCaptor.forClass(LlmUsage.class);
        org.mockito.Mockito.verify(usageMapper).insert(cap.capture());
        assertEquals(7L, cap.getValue().getConversationId(),
                "没写 conversation_id 的话，按对话查上下文永远是空的");
        assertEquals("web:1:x", cap.getValue().getSessionKey(),
                "session_key 仍要保留 —— 跨对话统计靠它");
    }
}
