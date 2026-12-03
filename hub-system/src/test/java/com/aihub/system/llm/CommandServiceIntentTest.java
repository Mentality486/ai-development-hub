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

    /**
     * 只测意图判定，所以依赖全部传 null。
     *
     * <p>{@code detect} 是纯字符串判定、不碰任何注入的字段，传 null 安全。
     * 这也意味着<b>构造器一旦加参数这里就要跟着改</b>——已经在记忆写入和会话
     * 这两次扩展上各踩过一次（编译能过、跑测试报 NoSuchMethod，因为
     * 类被重新编译而测试类还是旧签名）。
     * 传 null 而不是 mock：意义明确，且不会因为某个依赖新增方法而失效。
     */
    private final CommandService service = new CommandService(null, null, null, null, null);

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

    /**
     * 「记住 XXX」必须判成 REMEMBER，不能因为句子里有动作词就派活。
     *
     * <p>真事故：用户说「记住：我现在正在做的是『订单模块重构』，版本号 v3.2」，
     * 因为「重构」在动作词表里，被判成 CREATE_TASK，真建了一个任务、
     * 开了一个 git worktree、拉起 Claude Code 去改代码。用户只是想让小明记句话。
     *
     * <p>这条测试盯的不是"记住"这一个词，而是<b>优先级</b>：只要句首是记忆指令，
     * 后面哪怕全是动作词也不许派活。任何描述自己工作内容的句子都会踩这个坑。
     */
    @Test
    @DisplayName("「记住 XXX」优先于动作词：不许因为句中有「重构」就派活")
    void rememberWinsOverActionWords() {
        for (String s : new String[]{
                "记住：我现在正在做的是『订单模块重构』，版本号 v3.2",
                "记一下，我们的编译命令是 mvn -DskipTests package",
                "帮我记住：这个项目只支持 JDK 21，不要用 17",
                "记下来：部署前必须先跑数据库迁移",
                "请记住测试环境的入口是 18080"
        }) {
            CommandService.IntentResult r = service.detect(s);
            assertEquals(CommandService.Intent.REMEMBER, r.intent(),
                    "应判为记忆而非派活：" + s + "（实际原因：" + r.reason() + "）");
        }
    }

    @Test
    @DisplayName("记忆指令要把内容抠出来，不能把「记住：」也存进去")
    void rememberExtractsContent() {
        CommandService.IntentResult r = service.detect("记住：这个项目只支持 JDK 21");
        assertEquals(CommandService.Intent.REMEMBER, r.intent());
        assertEquals("这个项目只支持 JDK 21", r.extracted(),
                "提取到的应是记忆正文，不含前缀与冒号");

        // 中文逗号、句号、空格都可能是分隔符
        assertEquals("以后一律先跑测试",
                service.detect("记一下，以后一律先跑测试").extracted());
        assertEquals("小明是我给这个系统起的名字",
                service.detect("帮我记住 小明是我给这个系统起的名字").extracted());
    }

    @Test
    @DisplayName("只说了「记住」没内容 → 当聊天，别存一条空记忆")
    void rememberWithoutContentIsChat() {
        for (String s : new String[]{"记住", "记住：", "记一下。", "请记住   "}) {
            assertEquals(CommandService.Intent.CHAT, service.detect(s).intent(),
                    "没内容不该判 REMEMBER：" + s);
        }
    }

    @Test
    @DisplayName("「记得」不算记忆指令 —— 它多半出现在问句里")
    void plainJideIsNotRemember() {
        // 「记得上次那个任务吗」是问句。把「记得」加进前缀表，
        // 这类问句会被当成"让我记事"，然后存下一条毫无意义的记忆。
        //
        // 注意这里只断言"不是 REMEMBER"，不断言具体是哪个：
        // 这句话里有「任务」，判成 QUERY 是合理的（用户确实在问任务的事）。
        // 钉死成 CHAT 反而会把一条正确的判定判成错。
        CommandService.Intent result = service.detect("你记得上次那个任务吗").intent();
        assertEquals(false, result == CommandService.Intent.REMEMBER,
                "问句不该被当成记忆指令，实际：" + result);
    }
}
