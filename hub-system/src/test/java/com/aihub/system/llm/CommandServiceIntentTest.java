package com.aihub.system.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 意图判定的单测。
 *
 * 这里钉住两条互相拉扯的规则：
 * <ul>
 *   <li>「帮我看看任务怎么样了」字面有动作词「帮我」，但用户要的是状态，
 *       必须判 QUERY —— 判成建任务就会派个 Agent 去"查看任务"，白开一个 worktree。</li>
 *   <li>「帮我在 pms-server 里找一下有没有 X 类」字面有「有没有」「看看」这类查询词，
 *       但用户要的是去代码里找，必须判 CREATE_TASK —— 判成查询的话小明
 *       会回一段任务概况，用户要的答案一个字都没有，请求被静默吞掉。</li>
 * </ul>
 * 两条规则靠「强动作词&gt;状态词&gt;弱查询词」的分层实现，不是靠把词表调来调去。
 */
class CommandServiceIntentTest {

    private final CommandService service = new CommandService(null, null, null);

    @Test
    @DisplayName("状态词优先于弱查询词：帮我看看任务怎么样了 → QUERY")
    void queryWinsOverAction() {
        CommandService.IntentResult r = service.detect("帮我看看任务怎么样了");
        assertEquals(CommandService.Intent.QUERY, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("强动作词优先于状态词：任务列表排序不行，帮我改一下 → CREATE_TASK")
    void workWinsOverStatus() {
        CommandService.IntentResult r = service.detect("任务列表排序不对，帮我改一下");
        assertEquals(CommandService.Intent.CREATE_TASK, r.intent(), "实际原因：" + r.reason());
    }

    @Test
    @DisplayName("去代码里找东西是要干活，不是查状态")
    void codeLookupIsWork() {
        for (String s : new String[]{
                "帮我在 pms-server 里找一下有没有叫 PmsServerApplication 的启动类",
                "帮我查一下这个报错是哪一行引起的，定位一下",
                "分析一下这个模块有没有内存泄漏"
        }) {
            assertEquals(CommandService.Intent.CREATE_TASK, service.detect(s).intent(),
                    "应判为建任务：" + s);
        }
    }

    @Test
    @DisplayName("问系统状态不带动作词 → QUERY")
    void plainStatusQuery() {
        for (String s : new String[]{"现在任务怎么样了", "有几个任务在跑", "Agent 在线吗", "/status"}) {
            assertEquals(CommandService.Intent.QUERY, service.detect(s).intent(),
                    "应判为查询：" + s);
        }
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

    @Test
    @DisplayName("「在 README.md 末尾加一行」这类说法要判建任务 —— 靠文件+动词，不靠穷举词表")
    void fileAndVerbMeansWork() {
        for (String s : new String[]{
                "在 mgiot-pms 的 README.md 末尾加一行：本文档由 AI 研发中枢维护。",
                "把 application.yml 里的端口换成 18081",
                "删掉 pom.xml 里那个没用的依赖",
                "src/main/java 下的 UserService.java 加个方法"
        }) {
            assertEquals(CommandService.Intent.CREATE_TASK, service.detect(s).intent(),
                    "应判为建任务：" + s);
        }
    }

    @Test
    @DisplayName("只提文件名、没有改动意图，仍是聊天 —— 别因为出现 .java 就派活")
    void fileWithoutVerbStaysChat() {
        for (String s : new String[]{
                "README.md 这个文件是干什么的",
                "你们项目里有没有 application.yml"
        }) {
            CommandService.Intent result = service.detect(s).intent();
            assertEquals(CommandService.Intent.CHAT, result,
                    "只问文件是什么，不该派活：" + s);
        }
    }
}
