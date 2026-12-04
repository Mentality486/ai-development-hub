package com.aihub.system.llm;

import com.aihub.common.SettingReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link IntentJudge} 的单测。
 *
 * <p>它存在的理由（体检报告 S6）：规则表双向误判 ——
 * 「为什么编译不过」被判成派活（白开 worktree、白跑一次编译），
 * 「看看 pms 最近有什么改动」被判成闲聊（用户以为派下去了，其实什么也没做）。
 *
 * <p>所以这里钉的不只是"能问模型"，还有三条底线：
 * 关掉时<b>一次调用都不许发</b>、模型挂了要<b>干净地返回 null</b>、
 * 模型答非所问时<b>不猜</b>（回 null 让规则结果生效）。
 */
class IntentJudgeTest {

    private final LlmClient llm = mock(LlmClient.class);
    private final LlmUsageRecorder usage = mock(LlmUsageRecorder.class);
    private final SettingReader on = new SettingReader() {
        @Override
        public int intValue(String key, int fallback) {
            return fallback;
        }

        @Override
        public boolean boolValue(String key, boolean fallback) {
            return fallback;
        }
    };

    private IntentJudge judge(boolean enabled) {
        SettingReader s = new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return fallback;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                // 只对这一个键表态，别的键照旧走默认值
                return com.aihub.common.SettingKeys.INTENT_LLM_ENABLED.equals(key) ? enabled : fallback;
            }
        };
        return new IntentJudge(llm, s, usage);
    }

    private static LlmClient.Result answer(String content) {
        return new LlmClient.Result(content, "deepseek", "chat", 10, 3, 0, 120);
    }

    @Test
    @DisplayName("模型判 CREATE_TASK 就返回 CREATE_TASK")
    void returnsCreateTask() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("CREATE_TASK"));
        assertEquals(IntentJudge.CREATE_TASK, judge(true).judge(null, null, "把那个空指针修掉"));
    }

    @Test
    @DisplayName("模型判 CHAT 就返回 CHAT —— 「为什么编译不过」不该派活")
    void returnsChat() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("CHAT"));
        assertEquals(IntentJudge.CHAT, judge(true).judge(null, null, "为什么编译不过"));
    }

    @Test
    @DisplayName("模型判 QUERY 就返回 QUERY")
    void returnsQuery() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("QUERY"));
        assertEquals(IntentJudge.QUERY, judge(true).judge(null, null, "看看 pms 最近有什么改动"));
    }

    @Test
    @DisplayName("关掉时一次调用都不发")
    void disabledMeansNoCall() {
        assertNull(judge(false).judge(null, null, "为什么编译不过"));
        verify(llm, never()).chat(any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("空输入不问模型")
    void blankSkipsCall() {
        assertNull(judge(true).judge(null, null, "   "));
        assertNull(judge(true).judge(null, null, null));
        verify(llm, never()).chat(any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("模型挂了返回 null，绝不抛给调用方 —— 判定失败不该让消息发不出去")
    void callFailureIsSwallowed() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString()))
                .thenThrow(new LlmClient.LlmException("上游 500"));
        assertNull(judge(true).judge(null, null, "把那个空指针修掉"));
    }

    @Test
    @DisplayName("调用失败要记账，否则账单对不上")
    void failureIsRecorded() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString()))
                .thenThrow(new LlmClient.LlmException("上游 500"));
        judge(true).judge("deepseek", "chat", "在 README 末尾加一行");
        verify(usage).failure(eq(LlmUsage.SCENE_INTENT), isNull(), isNull(), isNull(),
                eq("deepseek"), eq("chat"), any(Long.class), any(RuntimeException.class));
    }

    @Test
    @DisplayName("成功也要记账，且不挂在任何会话上（别污染「这段对话占多少上下文」）")
    void successIsRecordedWithoutSession() {
        // 这一条明确走「带 provider/model」的调用路径，桩件也必须按这两个值匹配；
        // 否则 chat() 返回 null，被判成失败（这条用例第一次就是这么红的）。
        when(llm.chat(eq("deepseek"), eq("chat"), anyString(), anyString())).thenReturn(answer("CHAT"));
        judge(true).judge("deepseek", "chat", "你好");
        verify(usage).success(eq(LlmUsage.SCENE_INTENT), isNull(), isNull(), isNull(),
                any(LlmClient.Result.class));
    }

    @Test
    @DisplayName("模型答非所问时返回 null，让规则结果生效，而不是猜")
    void nonsenseReturnsNull() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString()))
                .thenReturn(answer("我觉得用户可能想改代码，但也可能是想了解原理。"));
        assertNull(judge(true).judge(null, null, "那个模块怎么回事"));
    }

    @Test
    @DisplayName("解析要吃得下标点、引号、小写、整句解释")
    void parseIsLenient() {
        assertEquals(IntentJudge.CREATE_TASK, IntentJudge.parse("CREATE_TASK."));
        assertEquals(IntentJudge.CREATE_TASK, IntentJudge.parse("  create_task  "));
        assertEquals(IntentJudge.CREATE_TASK, IntentJudge.parse("「CREATE_TASK」"));
        assertEquals(IntentJudge.CREATE_TASK, IntentJudge.parse("我判断是 CREATE_TASK"));
        assertEquals(IntentJudge.QUERY, IntentJudge.parse("QUERY\n"));
        assertEquals(IntentJudge.CHAT, IntentJudge.parse("*CHAT*"));
        assertNull(IntentJudge.parse(""));
        assertNull(IntentJudge.parse(null));
        assertNull(IntentJudge.parse("我不知道"));
    }

    @Test
    @DisplayName("CREATE_TASK 含 TASK，解析顺序不能把它判成别的")
    void createTaskIsNotConfusedWithOthers() {
        // 这一句同时含 QUERY 与 CREATE_TASK，必须优先 CREATE_TASK
        assertEquals(IntentJudge.CREATE_TASK,
                IntentJudge.parse("CREATE_TASK（不是 QUERY）"));
    }

    @Test
    @DisplayName("提示词要说清「判成派活比判成闲聊贵」，否则模型会乱派")
    void promptExplainsCost() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("CHAT"));
        judge(true).judge(null, null, "随便问问");
        org.mockito.ArgumentCaptor<String> sys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(llm).chat(isNull(), isNull(), sys.capture(), anyString());
        String prompt = sys.getValue();
        assertEquals(true, prompt.contains("CREATE_TASK"), "提示词里必须有三个类目");
        assertEquals(true, prompt.contains("拿不准时选 CHAT"), "必须给定不确定时的默认");
        assertEquals(true, prompt.contains("为什么编译不过"), "必须举那个真实误判的例子");
    }
}
