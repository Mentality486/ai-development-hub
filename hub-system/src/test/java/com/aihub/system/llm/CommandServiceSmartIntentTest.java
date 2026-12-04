package com.aihub.system.llm;

import com.aihub.common.SettingReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 规则 + 模型复核的合体测试（{@code detectSmart} / {@code refine}）。
 *
 * <p>体检报告 S6 的两个真实误判是这里的验收标准：
 * <ul>
 *   <li>「为什么编译不过」——「编译」在动作词表里，规则判成派活；</li>
 *   <li>「看看 pms 最近有什么改动」——规则判成闲聊，用户以为派下去了。</li>
 * </ul>
 *
 * <p>同样重要的是<b>不该问模型的时候一次都不要问</b>：每句闲聊都调一次模型，
 * 延迟和账单都不划算，而且模型偶尔会推翻一条本来判对的硬规则。
 */
class CommandServiceSmartIntentTest {

    private final LlmClient llm = mock(LlmClient.class);
    private final LlmUsageRecorder usage = mock(LlmUsageRecorder.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<IntentJudge> provider = mock(ObjectProvider.class);

    private static SettingReader settings(boolean enabled) {
        return new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return fallback;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return com.aihub.common.SettingKeys.INTENT_LLM_ENABLED.equals(key) ? enabled : fallback;
            }
        };
    }

    private CommandService service(boolean judgeEnabled) {
        IntentJudge judge = new IntentJudge(llm, settings(judgeEnabled), usage);
        when(provider.getIfAvailable()).thenReturn(judge);
        // 位次：llmClient, identityService, usageRecorder, conversation,
        //       memoryWriter, memoryExtractor, intentJudge, toolBox
        // 构造器一加参数这里就要跟着改 —— 这次是 toolBox（另一条改动加的），
        // 漏改的表现是 NoSuchMethodError 而不是编译错误（测试类用了旧签名）。
        return new CommandService(null, null, usage, null, null, null, provider, null);
    }

    private static LlmClient.Result answer(String content) {
        return new LlmClient.Result(content, "deepseek", "chat", 10, 3, 0, 120);
    }

    @Test
    @DisplayName("「为什么编译不过」：规则判派活，模型复核改成聊天")
    void whyCompileFailsIsChat() {
        // 先确认规则的原始判定确实是错的（否则这条用例测不到东西）
        CommandService plain = new CommandService(null, null, null, null, null);
        assertEquals(CommandService.Intent.CREATE_TASK, plain.detect("为什么编译不过").intent(),
                "规则本身应该判成 CREATE_TASK，这条用例才有意义");

        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("CHAT"));
        CommandService.IntentResult r = service(true).detectSmart("为什么编译不过");

        assertEquals(CommandService.Intent.CHAT, r.intent(), "实际原因：" + r.reason());
        assertEquals(true, r.reason().contains("模型复核"), "原因要写明是模型推翻的：" + r.reason());
        assertEquals(true, r.reason().contains("CREATE_TASK"), "原因要保留原判：" + r.reason());
    }

    @Test
    @DisplayName("「看看 pms 最近有什么改动」：规则判闲聊，模型复核改成查状态")
    void lookAtChangesIsQuery() {
        CommandService plain = new CommandService(null, null, null, null, null);
        assertEquals(CommandService.Intent.CHAT, plain.detect("看看 pms 最近有什么改动").intent(),
                "规则本身应该判成 CHAT，这条用例才有意义");

        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("QUERY"));
        CommandService.IntentResult r = service(true).detectSmart("看看 pms 最近有什么改动");

        assertEquals(CommandService.Intent.QUERY, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("文件+动词判出来的派活不问模型 —— 两个条件同时成立已经够硬")
    void strongWorkHintSkipsModel() {
        CommandService plain = new CommandService(null, null, null, null, null);
        assertEquals(CommandService.Intent.CREATE_TASK,
                plain.detect("在 README.md 末尾加一行").intent());
        assertEquals(CommandService.Intent.CREATE_TASK,
                service(true).detectSmart("在 README.md 末尾加一行").intent());
        verify(llm, never()).chat(any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("普通闲聊不问模型")
    void plainChatSkipsModel() {
        assertEquals(CommandService.Intent.CHAT, service(true).detectSmart("你好").intent());
        assertEquals(CommandService.Intent.CHAT, service(true).detectSmart("谢谢").intent());
        verify(llm, never()).chat(any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("关掉复核时规则结果原样生效")
    void disabledKeepsRule() {
        assertEquals(CommandService.Intent.CREATE_TASK,
                service(false).detectSmart("为什么编译不过").intent());
        verify(llm, never()).chat(any(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("模型挂了也不影响分流 —— 退回规则结果")
    void judgeFailureKeepsRule() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString()))
                .thenThrow(new LlmClient.LlmException("上游 500"));
        CommandService.IntentResult r = service(true).detectSmart("为什么编译不过");
        assertEquals(CommandService.Intent.CREATE_TASK, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("模型和规则判得一样时，保留规则的原因（别把「命中动作词」换成一段废话）")
    void sameVerdictKeepsRuleReason() {
        when(llm.chat(isNull(), isNull(), anyString(), anyString())).thenReturn(answer("CREATE_TASK"));
        CommandService.IntentResult r = service(true).detectSmart("为什么编译不过");
        assertEquals(CommandService.Intent.CREATE_TASK, r.intent());
        assertEquals(false, r.reason().contains("模型复核"), "同判时不该改原因：" + r.reason());
    }

    @Test
    @DisplayName("没有 IntentJudge 这个 bean 时（5 参构造）照常工作")
    void noJudgeBeanKeepsRule() {
        CommandService c = new CommandService(null, null, null, null, null);
        CommandService.IntentResult r = c.detectSmart("为什么编译不过");
        assertNotNull(r);
        assertEquals(CommandService.Intent.CREATE_TASK, r.intent());
    }

    @Test
    @DisplayName("detectSmart 永远不返回 null —— 分流是主链路，判不出来也要能让用户说话")
    void neverReturnsNull() {
        for (String s : new String[]{"", "   ", "你好", "为什么编译不过", "在 README.md 末尾加一行"}) {
            assertNotNull(service(true).detectSmart(s), "输入：" + s);
        }
    }
}
