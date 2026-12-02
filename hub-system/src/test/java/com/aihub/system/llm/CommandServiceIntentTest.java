package com.aihub.system.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 意图判定的单测。
 *
 * 这里钉住的是"先查后做"这个顺序：用户说「帮我看看任务怎么样了」，
 * 字面上有动作词「帮我」，但他要的是状态而不是改代码。如果判定顺序反过来，
 * 这句话会被当成建任务，小明就会去派活 —— 那是明显的误解。
 */
class CommandServiceIntentTest {

    private final CommandService service = new CommandService(null, null);

    @Test
    @DisplayName("查询优先于动作：帮我看看任务怎么样了 → QUERY")
    void queryWinsOverAction() {
        CommandService.IntentResult r = service.detect("帮我看看任务怎么样了");
        assertEquals(CommandService.Intent.QUERY, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("明确的开发动作 → CREATE_TASK")
    void actionWordsCreateTask() {
        CommandService.IntentResult r = service.detect("帮我修复一下空指针");
        assertEquals(CommandService.Intent.CREATE_TASK, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("闲聊 → CHAT")
    void plainChat() {
        CommandService.IntentResult r = service.detect("你好，你是谁");
        assertEquals(CommandService.Intent.CHAT, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("斜杠命令一律按查询处理")
    void slashCommandIsQuery() {
        assertEquals(CommandService.Intent.QUERY, service.detect("/agents").intent());
        assertEquals(CommandService.Intent.QUERY, service.detect("/status").intent());
        assertEquals(CommandService.Intent.QUERY, service.detect("/tasks").intent());
    }

    @Test
    @DisplayName("空输入不猜，判 UNKNOWN")
    void blankIsUnknown() {
        assertEquals(CommandService.Intent.UNKNOWN, service.detect("").intent());
        assertEquals(CommandService.Intent.UNKNOWN, service.detect("   ").intent());
        assertEquals(CommandService.Intent.UNKNOWN, service.detect(null).intent());
    }

    @Test
    @DisplayName("判定必须给出原因，便于在界面上向用户解释")
    void alwaysExplain() {
        for (String s : new String[]{"帮我修改 A.java", "现在几个任务", "随便聊聊", "/help"}) {
            String reason = service.detect(s).reason();
            assertEquals(true, reason != null && !reason.isBlank(), "缺少原因：" + s);
        }
    }
}
