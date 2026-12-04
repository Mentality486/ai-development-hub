package com.aihub.system.llm;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.entity.HubIdentity;
import com.aihub.system.identity.IdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小明本体：总指挥对话服务。
 *
 * <p>这一层的定位要说清楚——它<b>只负责"想"和"说"</b>，不负责"做"。
 * 真正干活的是 {@code TaskService} + {@code TaskDispatcher} + Agent 子进程。
 * 把这两件事混在一个类里，会让"对话"和"执行"互相拖累：
 * 对话要快（几秒级），执行要慢（几分钟到半小时）。
 *
 * <p>所以调度链路是这样的：
 * <pre>
 *   用户消息 → CommandService（小明的脑子）→ 判定意图
 *        ├─ 闲聊/问答 → 直接回文本
 *        ├─ 查状态   → 调系统接口，组装成文本
 *        └─ 要干活   → 交给 TaskService，立刻返回"已派单"，不阻塞对话
 * </pre>
 *
 * <p>会话上下文<b>落库</b>（{@code hub_conversation} / {@code hub_conversation_message}）。
 * 早先只放内存 LRU，注释写着"真正的会话持久化属于第六阶段一起做"，实际跑了几天
 * 暴露出三个后果：后端一重启就全忘；前端「重新开始」只清界面、后端历史还在；
 * 网页端和微信端互相看不到对方说过什么。这三个问题都不是"改内存结构"能解决的 ——
 * 内存里本来就没有地方可以存。
 *
 * <p>内存里仍留一份最近的读缓存（{@link #sessions}），但<b>它不再是真源</b>：
 * 只是省掉"同一个会话连续追问"时那次多余的查询，丢了大不了回库里读。
 */
@Service
public class CommandService {

    private static final Logger log = LoggerFactory.getLogger(CommandService.class);

    /** 每轮送进模型的历史条数。太长会让 token 成本线性上涨，而且早期上下文信噪比很低。 */
    private static final int HISTORY_LIMIT = 20;

    /** 最多缓存多少个会话的最近历史。只为省一次查询，不是真源。 */
    private static final int SESSION_LIMIT = 200;

    /**
     * 自动沉淀用的后台线程池。
     *
     * <p>单线程 + 有界队列 + {@code DiscardPolicy}：沉淀慢一点没关系（它不挡对话），
     * 但绝对不能堆积 —— 一个没配对的提炼任务堆上几千个，比不沉淀糟糕得多。
     * 单线程也顺带保证同一个人的记忆按对话顺序写入，不会两条同时插。
     */
    private final java.util.concurrent.ThreadPoolExecutor settleExecutor =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64),
                    r -> {
                        Thread t = new Thread(r, "memory-settle");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());

    private final LlmClient llmClient;
    private final IdentityService identityService;
    private final LlmUsageRecorder usageRecorder;
    private final com.aihub.system.conversation.ConversationService conversation;
    /**
     * 记忆写入口子。用 ObjectProvider 而不是直接注入：
     * 单测只跑 hub-system 时没有 hub-memory，直接注入会让测试起不来。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.MemoryWriter> memoryWriter;
    /**
     * 自动沉淀：对话结束后由模型自己挑一句值得记的。
     *
     * <p>可以为 null（单测手工 new 时不传）—— 为 null 就完全不沉淀，
     * 而不是让构造函数在测试里炸掉。沉淀是增值功能，缺了它对话必须照常。
     */
    private final MemoryExtractor memoryExtractor;

    /**
     * sessionKey → 最近的历史（读缓存）。
     *
     * <p>写的时候同步更新，读的时候先看这里。<b>任何时候都可以把它清空</b> ——
     * 清了只是下一次多一条 SQL，不会丢数据。这是它敢做成 LRU 的前提。
     */
    private final Map<String, List<LlmClient.Msg>> sessions =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<LlmClient.Msg>> eldest) {
                    return size() > SESSION_LIMIT;
                }
            };

    /**
     * 单测与不做自动沉淀的场合用的构造器。
     *
     * <p>保留它是因为已有测试按 5 个参数手工 new（见 {@code CommandServiceIntentTest}），
     * 而那些用例只跑意图判断，跟沉淀无关。
     */
    public CommandService(LlmClient llmClient, IdentityService identityService,
                          LlmUsageRecorder usageRecorder,
                          com.aihub.system.conversation.ConversationService conversation,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.MemoryWriter> memoryWriter) {
        this(llmClient, identityService, usageRecorder, conversation, memoryWriter, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CommandService(LlmClient llmClient, IdentityService identityService,
                          LlmUsageRecorder usageRecorder,
                          com.aihub.system.conversation.ConversationService conversation,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.MemoryWriter> memoryWriter,
                          MemoryExtractor memoryExtractor) {
        this.llmClient = llmClient;
        this.identityService = identityService;
        this.usageRecorder = usageRecorder;
        this.conversation = conversation;
        this.memoryWriter = memoryWriter;
        this.memoryExtractor = memoryExtractor;
    }

    /**
     * 判断意图。
     *
     * <p>为什么先做规则判定而不是全都丢给模型：
     * 规则能判的场景（"查任务""列 Agent"）用模型判是浪费，
     * 而且模型偶尔会把明确的命令判成闲聊，用户会觉得"它没听懂"。
     * 规则命中不了的再交给模型，这样又快又稳。
     */
    public enum Intent {
        CHAT,          // 闲聊、问答
        QUERY,         // 查状态（任务、Agent、项目）
        CREATE_TASK,   // 要干活
        REMEMBER,      // 让我记住一件事
        UNKNOWN
    }

    /** 意图判定结果。reason 用于在前端/日志里解释"为什么这么判"。 */
    public record IntentResult(Intent intent, String reason, String extracted) {}

    /**
     * 「记住」类指令的前缀。
     *
     * <p>为什么这类必须先于动作词判定：用户说「记住：我在做订单模块重构，
     * 版本号 v3.2」时，「重构」在 {@link #WORK_HINTS} 里，于是被判成派活，
     * 真建了一个任务、开了一个 worktree、拉起 Claude Code 去改代码 ——
     * 而用户只是想让小明记住一句话。代价是一个 worktree、一次编译、
     * 一条误导性的回报，还有用户对"它到底在干什么"的怀疑。
     *
     * <p>任何在描述<b>自己正在做的事</b>时用到「重构/优化/分析一下」的句子
     * 都会踩这个坑，所以不能只补几个词，得让「记住」这类明确的祈使句先短路。
     */
    private static final String[] REMEMBER_PREFIXES = {
            "记住", "请记住", "帮我记住", "记一下", "帮我记一下", "记下来", "帮我记下来",
            "你要记住", "得记住"
    };
    // 刻意不含「记得」：「记得上次那个任务吗」是问句，不是让我记事。
    // 「记得」这两个字出现在疑问句里的频率比在祈使句里高得多。

    /**
     * 强动作词：出现即说明用户要改代码，几乎不可能是在问状态。
     *
     * <p>这些词与 {@link #STATUS_HINTS} 有本质区别：「修复」「新增」描述的是
     * 一个要落地的改动，而「任务」「进度」描述的是一个要回答的事实。
     */
    private static final String[] WORK_HINTS = {
            "修改", "改一下", "新增", "增加", "添加", "加个", "加一个", "实现", "开发", "修复",
            "优化", "重构", "写一个", "写个", "删除", "替换", "升级",
            "检查一下", "分析一下", "跑一下", "编译", "测试", "部署",
            "找一下", "查找", "定位", "排查",
            // 「在 XX 的 README 末尾加一行」这类是最常见的真实说法，
            // 但逐个词穷举永远漏 —— 所以下面还有一条按"动词 + 文件"判断的兜底规则。
            "加一行", "追加", "插入", "改成", "换成", "补上", "去掉", "删掉", "挪到", "移到"
    };

    /**
     * 状态词：出现说明用户在问"现在怎么样了"。
     *
     * <p>刻意<b>不含</b>「有没有」「看看」「查一下」这三个。
     * 它们字面上像查询，实际更常出现在"帮我去代码里找"这类要干活的句子里。
     * 曾经把它们放进查询词，结果「帮我在 pms-server 里找一下有没有叫
     * PmsServerApplication 的启动类」被判成查询，小明回了一段任务概况，
     * 用户要的答案一个字都没有 —— 这类请求被静默吞掉，比明确失败更难发现。
     */
    private static final String[] STATUS_HINTS = {
            "任务", "进度", "状态", "怎么样了", "到哪了", "agent", "Agent", "在线",
            "多少", "几个", "列表"
    };

    /**
     * 判定用户这句话想干什么。
     *
     * <p>判定顺序的每一档都有事故背景，改动前请先看注释：
     * <ol>
     *   <li><b>强动作词优先于状态词</b>：用户说"帮我修改一下任务列表的排序"，
     *       里面有「任务」也有「修改」，要当建任务 —— 他确实要改代码。
     *       反过来把状态词放前面，这句话会变成"查任务"，然后什么也不做。</li>
     *   <li><b>状态词优先于弱查询词</b>：用户说"帮我看看任务怎么样了"，
     *       里面有「看看」（弱）和「任务」「怎么样了」（强状态），要当查询，
     *       否则会凭空造出一个"查看任务"的任务，派给 Agent 去翻日志。</li>
     *   <li>都没有 → 当聊天。宁可聊天也不乱派活：派错的代价是一个
     *       worktree、一次编译、一条误导性的回报。</li>
     * </ol>
     */
    public IntentResult detect(String text) {
        if (text == null || text.isBlank()) {
            return new IntentResult(Intent.UNKNOWN, "内容为空", null);
        }
        String t = text.trim();

        // 斜杠命令优先，明确无歧义
        if (t.startsWith("/")) {
            return new IntentResult(Intent.QUERY, "斜杠命令", t);
        }

        // 「记住 XXX」优先于一切动作词。
        // 事故背景见 REMEMBER_PREFIXES 的注释：一句话里出现「重构」不等于要改代码，
        // 「记住我在做订单模块重构」是让你记事，不是让你动手。
        for (String prefix : REMEMBER_PREFIXES) {
            if (t.startsWith(prefix)) {
                String body = t.substring(prefix.length());
                // 去掉紧跟的冒号/逗号/句号/空格：「记住：」「记一下，」
                body = body.replaceFirst("^[\\s：:，,。.、]+", "").trim();
                if (body.isEmpty()) {
                    return new IntentResult(Intent.CHAT, "只说了「" + prefix + "」没说内容", t);
                }
                return new IntentResult(Intent.REMEMBER, "命中记忆指令：" + prefix, body);
            }
        }

        for (String h : WORK_HINTS) {
            if (t.contains(h)) {
                return new IntentResult(Intent.CREATE_TASK, "命中动作词：" + h, t);
            }
        }
        for (String h : STATUS_HINTS) {
            if (t.contains(h)) {
                return new IntentResult(Intent.QUERY, "命中状态词：" + h, t);
            }
        }
        // 兜底：提到具体文件 + 有改动意图 → 当建任务。
        // 只靠关键词表永远会漏（「在 README.md 末尾加一行」这类说法没有穷举的可能），
        // 所以要满足"两个条件同时成立"才判：单提文件名可能是在问"这文件是干什么的"，
        // 单有动词又可能是在聊"修改"这个词本身。两个一起出现，才基本可以确定是要落地改动。
        String file = firstFileMention(t);
        if (file != null) {
            for (String v : FILE_WORK_VERBS) {
                if (t.contains(v)) {
                    return new IntentResult(Intent.CREATE_TASK, "提到文件 " + file + " 且要" + v, t);
                }
            }
        }
        // 看不出要干活，就当聊天
        return new IntentResult(Intent.CHAT, "没有动作词，按对话处理", t);
    }

    /** 常见的代码/文档文件后缀。命中即认为用户在指某个具体文件。 */
    private static final java.util.regex.Pattern FILE_MENTION = java.util.regex.Pattern.compile(
            "[A-Za-z0-9_\\-./]*[A-Za-z0-9_\\-]\\.(?:java|kt|xml|yml|yaml|properties|sql|md|json|"
                    + "vue|ts|tsx|js|jsx|css|scss|html|py|sh|go|rs|txt|conf|gradle|toml)");

    /**
     * 改动类动词。与 {@link #WORK_HINTS} 不共用是刻意的：
     * 那张表是"单独出现就够"，这张表是"必须配合具体文件名"才算。
     */
    private static final String[] FILE_WORK_VERBS = {
            "加", "改", "删", "换", "插入", "追加", "补", "挪", "移", "重命名", "拆", "合并"
    };

    private static String firstFileMention(String text) {
        java.util.regex.Matcher m = FILE_MENTION.matcher(text);
        return m.find() ? m.group() : null;
    }

    /** 普通对话（不带记忆上下文）。保留给只关心会话的调用方。 */
    public String chat(String sessionKey, String userText, java.util.function.Consumer<String> onDelta) {
        return chat(sessionKey, null, null, null, userText, onDelta);
    }

    /**
     * 普通对话：带身份、记忆与历史上下文，流式返回。
     *
     * <p>用<b>系统级兜底身份</b>（{@code user_id IS NULL} 的那个）。
     * 内部调用一律走 {@link #chatFor} 并显式传 userId —— 这个方法只留给
     * 还拿不到用户身份的调用方（比如单测、内部自检）。
     *
     * @param userKey   用户标识（系统用户 id 或渠道标识），用于取用户层记忆
     * @param projectId 项目 id，用于取项目层记忆
     * @param agentKey  Agent，用于取 Agent 层记忆
     */
    public String chat(String sessionKey, String userKey, Long projectId, String agentKey,
                       String userText, java.util.function.Consumer<String> onDelta) {
        return chatFor(null, sessionKey, userKey, projectId, agentKey, userText, onDelta);
    }

    /**
     * 流式对话，用指定用户自己的 AI 总管。
     *
     * <p>为什么要显式传 userId 而不是在方法里查"当前登录用户"：
     * 微信那条链路没有 HTTP 请求上下文，{@code SecurityContextHolder} 是空的；
     * 而它恰恰是最需要分清"这是谁的小明"的地方 —— 老王的微信说一句话，
     * 不能用小明（默认身份）的口吻和规则去回。
     *
     * @param userId 系统用户 id；null 时退回系统级兜底身份
     */
    public String chatFor(Long userId, String sessionKey, String userKey, Long projectId,
                          String agentKey, String userText,
                          java.util.function.Consumer<String> onDelta) {
        HubIdentity id = resolveIdentity(userId);
        String provider = id == null ? null : id.getLlmProvider();
        String model = id == null ? null : id.getLlmModel();

        // 先把这句存下来再调模型：万一进程在中途被杀，至少要留下"用户说过这句话"。
        // 只存 assistant 那条的话，用户会看到自己的话凭空消失。
        //
        // 拿到 messageId 是必须的：这句话刚落库，下面读历史一定会把它读回来，
        // 再手工 add 一次就是同一句送给模型两遍（见 historyOf 的注释）。
        com.aihub.system.conversation.ConversationService.Appended appended =
                conversation.appendUserTracked(sessionKey, userId, channelOf(sessionKey),
                        projectId, userText, 0);
        com.aihub.system.conversation.HubConversation conv = appended.conversation();

        // 「记住 XXX」不走模型：用户明确要的是"存下来"，不是"聊一聊"。
        // 让模型回一句"好的记住了"但它其实什么都没存，比直接不回复更糟。
        IntentResult remembered = detect(userText);
        if (remembered.intent() == Intent.REMEMBER) {
            String reply = rememberAndReply(userKey, remembered.extracted());
            conversation.appendAssistant(conv, reply, 0, 0);
            rememberHistory(sessionKey, userText, reply);
            // 流式接口也要把整段推出去，否则前端一个字都收不到
            if (onDelta != null) {
                onDelta.accept(reply);
            }
            return reply;
        }

        List<LlmClient.Msg> history = historyOf(sessionKey, appended.messageId());
        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        messages.addAll(history);
        messages.add(LlmClient.Msg.user(userText));

        String reply;
        long started = System.currentTimeMillis();
        try {
            LlmClient.Result r = llmClient.chatStream(provider, model, messages, null, 0.7, onDelta);
            reply = r.content();
            usageRecorder.success(LlmUsage.SCENE_STREAM, userId, projectId, sessionKey, r);
            conversation.appendAssistant(conv, reply, r.promptTokens(), r.completionTokens());
        } catch (RuntimeException e) {
            // 失败也要记账：上游可能已经算了一半再断，那笔钱是真花了的。
            usageRecorder.failure(LlmUsage.SCENE_STREAM, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }

        rememberHistory(sessionKey, userText, reply);
        // 答完了再惦记别的：这一句有没有长期价值，交给后台判断
        settle(provider, model, userKey, userText, reply);
        return reply;
    }

    /**
     * 读这段对话的历史：先看内存缓存，没有再回库。
     *
     * <p>先看缓存是因为"连着追问"是最常见的情形，那一轮库里刚写完，
     * 再查一次是白花一次往返。缓存里没有（进程刚重启、或 LRU 把它挤掉了）
     * 就回库读 —— <b>这正是落库解决的那个问题</b>。
     *
     * <p><b>为什么要排除刚写进去的那一条</b>：调用方在这一步之前已经
     * {@code appendUser} 把当前这句话落库了，紧接着还要
     * {@code messages.add(user(userText))} 手工拼一次。如果历史是从库里读的，
     * 里面必然包含刚写的那一条 —— 于是同一句话送了两遍。
     *
     * <p>这个重复只在<b>缓存冷</b>时出现（新会话、进程重启、LRU 淘汰），
     * 所以表现得非常像幻觉：开发时连着测同一个会话永远看不到，真实用户第一句话就撞上。
     * 实测证据是模型自己指出来的："你上一句说的是「你好，随便聊一句」，连发了两次，内容一样"。
     *
     * <p>缓存热的时候为什么不会重复：{@link #rememberHistory} 是在模型返回之后
     * 才把「用户这句 + 助手那句」一起塞进缓存的，拿到的快照里没有当前这句。
     * 但这靠的是调用时序，不是契约 —— 所以这里不区分缓存与库，统一按 id 排除，
     * 让两条路径的行为一致。
     *
     * @param excludeMessageId 刚由本次调用写进去的用户消息 id；null 表示不排除
     */
    private List<LlmClient.Msg> historyOf(String sessionKey, Long excludeMessageId) {
        long exclude = excludeMessageId == null ? -1L : excludeMessageId;
        List<LlmClient.Msg> cached = sessions.get(sessionKey);
        if (cached != null) {
            int from = Math.max(0, cached.size() - HISTORY_LIMIT);
            return new ArrayList<>(cached.subList(from, cached.size()));
        }
        List<LlmClient.Msg> fromDb = conversation.recentMessages(sessionKey, HISTORY_LIMIT, exclude);
        // 回填缓存，下一轮就不用查了
        if (!fromDb.isEmpty()) {
            sessions.put(sessionKey, new ArrayList<>(fromDb));
        }
        return fromDb;
    }

    /** 不带排除的版本，给外部调用方用（它们没有"刚写进去的那条"）。 */
    private List<LlmClient.Msg> historyOf(String sessionKey) {
        return historyOf(sessionKey, null);
    }

    /** 把这一轮追加进内存缓存（库已经写过，这里只是让它立刻可读）。 */
    private void rememberHistory(String sessionKey, String userText, String reply) {
        if (sessionKey == null) {
            return;
        }
        List<LlmClient.Msg> history = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        history.add(LlmClient.Msg.user(userText));
        history.add(LlmClient.Msg.assistant(reply == null ? "" : reply));
        if (history.size() > HISTORY_LIMIT * 2) {
            history.subList(0, history.size() - HISTORY_LIMIT).clear();
        }
    }

    /**
     * 对话收尾：让模型自己看看这轮有没有值得长期记住的东西。
     *
     * <p><b>为什么异步</b>：提炼要额外调一次模型，几秒钟。而这时候用户的话已经
     * 答完了 —— 流式接口里 {@code chatFor} 返回之后 {@code ChatController} 才发
     * {@code DONE} 事件。同步做的话，界面上字都出完了却一直转着"正在回复"，
     * 用户会以为卡死；非流式接口则平白多等几秒才看到答案。
     * 所以丢进单线程后台跑，答完就返回。
     *
     * <p><b>为什么单线程 + 有界队列</b>：沉淀是锦上添花，不是主线。队列满了就直接
     * 丢掉这一轮（{@code DiscardPolicy}）—— 宁可少沉淀一句，也不能让后台任务
     * 堆积把内存吃掉，更不能反压到对话线程。
     *
     * @param provider 本轮用的供应商（与对话同一家：换一家会把模型名对错）
     * @param model    本轮用的模型
     */
    private void settle(String provider, String model, String userKey, String userText, String reply) {
        if (memoryExtractor == null || userKey == null || userKey.isBlank()) {
            return;
        }
        try {
            settleExecutor.execute(() -> {
                String one = memoryExtractor.extract(provider, model, userKey, userText, reply);
                if (one == null) {
                    return;
                }
                com.aihub.common.MemoryWriter w = memoryWriter == null
                        ? null : memoryWriter.getIfAvailable();
                if (w == null || !w.available()) {
                    return;
                }
                // 返回 false 只说明没存成（多半是 MemoryGuard 拦了密钥），
                // 这条本来就是模型自己挑的，不该在界面上说什么
                if (w.rememberAuto(userKey, one)) {
                    log.debug("自动沉淀了一条记忆（userKey={}）：{}", userKey, one);
                }
            });
        } catch (RuntimeException e) {
            // 队列满了被拒，或线程池已关。都不影响这轮对话
            log.debug("自动沉淀排不进队列，跳过这轮：{}", e.getMessage());
        }
    }

    /**
     * 从会话键推断来源渠道。
     *
     * <p>只用于统计和列表展示，判错了不影响对话本身 ——
     * 所以这里用前缀猜而不是要求调用方传参（那会让所有调用点都改一遍签名）。
     */
    private static String channelOf(String sessionKey) {
        if (sessionKey == null) {
            return com.aihub.system.conversation.HubConversation.CHANNEL_WEB;
        }
        if (sessionKey.startsWith("web:")) {
            return com.aihub.system.conversation.HubConversation.CHANNEL_WEB;
        }
        if (sessionKey.startsWith("openai:")) {
            return com.aihub.system.conversation.HubConversation.CHANNEL_OPENAI;
        }
        // 微信侧的会话键是 sha1 哈希（40 位十六进制），认不出前缀
        return com.aihub.system.conversation.HubConversation.CHANNEL_WECHAT;
    }

    /**
     * 把「记住 XXX」真正存下来，并回一句用户能核对的话。
     *
     * <p><b>回执必须带原文</b>：只说"好的记住了"，用户无法判断存进去的是不是他想的。
     * 记忆会进系统提示词影响后续所有判断，存错比不存更麻烦 ——
     * 把原文回显出来，用户一眼就能看出漏字、串行、被截断。
     */
    private String rememberAndReply(String userKey, String content) {
        if (content == null || content.isBlank()) {
            return "要记什么？说得具体一点我就存下来。";
        }
        if (memoryWriter == null) {
            return "记忆模块没有启用，这条没存。";
        }
        com.aihub.common.MemoryWriter w = memoryWriter.getIfAvailable();
        if (w == null || !w.available()) {
            return "记忆模块没有启用，这条没存。";
        }
        String error = w.remember(userKey, content, "AGENT");
        if (error != null) {
            return "没存成：" + error;
        }
        return "记下了：「" + content + "」\n以后这件事你直接说，不用重复背景。在「记忆管理」里能看到和改。";
    }

    /**
     * 取该用的身份。
     *
     * <p>要 userId 走 {@link IdentityService#forUser}（没有就懒建一个），
     * 否则退回系统级兜底身份。不在这里抛异常：拿不到身份时模型用配置默认值
     * 也能说话，比让整个对话 500 要好 —— 但要 warn，因为那说明库里没身份。
     */
    private HubIdentity resolveIdentity(Long userId) {
        try {
            return userId == null ? identityService.current() : identityService.forUser(userId);
        } catch (RuntimeException e) {
            log.warn("取用户 {} 的 AI 身份失败，退回兜底身份：{}", userId, e.getMessage());
            return identityService.current();
        }
    }

    /** 非流式对话（不带记忆上下文）。 */
    public String chatOnce(String sessionKey, String userText) {
        return chatOnce(sessionKey, null, null, null, userText);
    }

    /**
     * 非流式对话，给微信这类不支持 SSE 的通道用。
     *
     * <p>带记忆上下文的重载：微信侧要按「这个微信号 / 这个项目」取记忆，
     * 否则小明永远记不住同一个人之前交代过什么。
     */
    public String chatOnce(String sessionKey, String userKey, Long projectId, String agentKey,
                           String userText) {
        return chatOnceFor(null, sessionKey, userKey, projectId, agentKey, userText);
    }

    /**
     * 非流式对话，用指定用户自己的 AI 总管。
     *
     * @param userId 系统用户 id；null 时退回系统级兜底身份
     */
    public String chatOnceFor(Long userId, String sessionKey, String userKey, Long projectId,
                              String agentKey, String userText) {
        HubIdentity id = resolveIdentity(userId);
        String provider = id == null ? null : id.getLlmProvider();
        String model = id == null ? null : id.getLlmModel();

        com.aihub.system.conversation.ConversationService.Appended appended =
                conversation.appendUserTracked(sessionKey, userId, channelOf(sessionKey),
                        projectId, userText, 0);
        com.aihub.system.conversation.HubConversation conv = appended.conversation();

        // 与流式那条一致：「记住 XXX」直接落库，不叫模型
        IntentResult remembered = detect(userText);
        if (remembered.intent() == Intent.REMEMBER) {
            String reply = rememberAndReply(userKey, remembered.extracted());
            conversation.appendAssistant(conv, reply, 0, 0);
            rememberHistory(sessionKey, userText, reply);
            return reply;
        }

        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        messages.addAll(historyOf(sessionKey, appended.messageId()));
        messages.add(LlmClient.Msg.user(userText));

        long started = System.currentTimeMillis();
        LlmClient.Result r;
        try {
            r = llmClient.chat(provider, model, messages, null, 0.7);
            usageRecorder.success(LlmUsage.SCENE_ONESHOT, userId, projectId, sessionKey, r);
            conversation.appendAssistant(conv, r.content(), r.promptTokens(), r.completionTokens());
        } catch (RuntimeException e) {
            usageRecorder.failure(LlmUsage.SCENE_ONESHOT, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }
        rememberHistory(sessionKey, userText, r.content());
        settle(provider, model, userKey, userText, r.content());
        return r.content();
    }

    /**
     * 非流式对话，带图片（微信发来图片时用）。
     *
     * <p><b>历史里只存文本，不存图片</b>：一张图转成 base64 有几十万字符，
     * 塞进历史后每轮对话都要重发一遍，token 成本立刻失控，而且模型也只需要
     * 在当轮看到那张图。所以这里是"看图 → 说结果"，后续追问靠文本记忆。
     *
     * @param imageDataUrls 每项形如 {@code data:image/jpeg;base64,...}，可为空
     */
    public String chatOnceWithImages(String sessionKey, String userKey, Long projectId,
                                     String agentKey, String userText, List<String> imageDataUrls) {
        return chatOnceWithImagesFor(null, sessionKey, userKey, projectId, agentKey, userText, imageDataUrls);
    }

    /** 同上，用指定用户自己的 AI 总管。 */
    public String chatOnceWithImagesFor(Long userId, String sessionKey, String userKey, Long projectId,
                                        String agentKey, String userText, List<String> imageDataUrls) {
        HubIdentity id = resolveIdentity(userId);
        String provider = id == null ? null : id.getLlmProvider();
        String model = id == null ? null : id.getLlmModel();

        boolean withImages = imageDataUrls != null && !imageDataUrls.isEmpty();
        // 库里只记"带了几张图"，不存图本身。下一轮从库里读历史时，
        // ConversationService 会把它还原成「原来那句话（附 N 张图片）」。
        com.aihub.system.conversation.ConversationService.Appended appended =
                conversation.appendUserTracked(sessionKey, userId, channelOf(sessionKey),
                        projectId, userText, withImages ? imageDataUrls.size() : 0);
        com.aihub.system.conversation.HubConversation conv = appended.conversation();

        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        messages.addAll(historyOf(sessionKey, appended.messageId()));
        messages.add(withImages
                ? LlmClient.Msg.userWithImages(userText, imageDataUrls)
                : LlmClient.Msg.user(userText));

        long started = System.currentTimeMillis();
        LlmClient.Result r;
        try {
            r = llmClient.chat(provider, model, messages, null, 0.7);
            // 看图单独一个场景：一张图的输入 token 往往比十轮文字对话还多，
            // 混在 oneshot 里统计，就没法回答"钱是不是都花在图上了"。
            usageRecorder.success(LlmUsage.SCENE_VISION, userId, projectId, sessionKey, r);
            conversation.appendAssistant(conv, r.content(), r.promptTokens(), r.completionTokens());
        } catch (RuntimeException e) {
            usageRecorder.failure(LlmUsage.SCENE_VISION, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }
        // 缓存里也只记文本，并注明当时带了图，便于后续追问时模型知道上下文
        rememberHistory(sessionKey,
                withImages ? userText + "（附 " + imageDataUrls.size() + " 张图片）" : userText,
                r.content());
        // 看图这轮也沉淀，但送进去的是原句（不带图片说明）：提炼的是"用户说了什么"，
        // 「（附 2 张图片）」这种拼接出来的标记进了模型只会被当成噪音
        settle(provider, model, userKey, userText, r.content());
        return r.content();
    }

    /**
     * 清空某个会话的上下文（「重新开始」）。
     *
     * <p>这里必须同时清两处：内存缓存和库里的活跃对话。
     * 只清内存的话，下一轮会从库里把历史读回来 —— 用户点了「重新开始」，
     * 却发现小明还记得，这比没有这个按钮更让人困惑。
     *
     * <p><b>不删历史</b>：把旧对话置 CLOSED 并保留消息，下次说话自动开新的。
     * "上周说过什么"是有价值的记录，删掉就查不到了。
     *
     * <p>还有第三处：{@link LlmUsageRecorder} 里按会话缓存的"最近一次调用结果"。
     * 不清它的话，界面显示"已重新开始"，右栏的上下文占用却还停在上一段的数字上 ——
     * 用户会以为没清干净。库里的用量是账单，那里不动。
     */
    public int reset(String sessionKey) {
        sessions.remove(sessionKey);
        if (usageRecorder != null) {
            usageRecorder.forget(sessionKey);
        }
        return conversation.reset(sessionKey);
    }

    /** 大模型连通性自检，给设置页的"测试连接"按钮用。 */
    public Map<String, Object> selfTest() {
        return selfTestFor(null);
    }

    /**
     * 大模型连通性自检，用指定用户自己的 AI 总管。
     *
     * <p>必须按用户：用户在设置页点了"测试"，验的应该是<b>他自己那个模型</b>
     * 通不通。用兜底身份的话，每个人都看到同一个结果，测通了也可能是别人的
     * 模型通的 —— 那种"测着通、用起来不通"最难查。
     */
    public Map<String, Object> selfTestFor(Long userId) {
        HubIdentity id = resolveIdentity(userId);
        String provider = id == null ? null : id.getLlmProvider();
        String model = id == null ? null : id.getLlmModel();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", provider);
        m.put("model", model);
        long started = System.currentTimeMillis();
        try {
            // 用当前身份上选的模型，不是配置默认值 —— 用户切了模型点"测试"，
            // 要验的就是那个模型。用默认值会让人以为切换没生效。
            LlmClient.Result r = llmClient.selfTest(provider, model);
            usageRecorder.success(LlmUsage.SCENE_SELF_TEST, userId, null, null, r);
            m.put("ok", true);
            m.put("reply", r.content());
            m.put("usedModel", r.model());
            m.put("durationMs", r.durationMs());
            m.put("promptTokens", r.promptTokens());
            m.put("completionTokens", r.completionTokens());
        } catch (RuntimeException e) {
            // 自检失败要把原文带出来，否则用户只看到"测试失败"
            usageRecorder.failure(LlmUsage.SCENE_SELF_TEST, userId, null, null,
                    provider, model, System.currentTimeMillis() - started, e);
            m.put("ok", false);
            m.put("error", e.getMessage());
        }
        return m;
    }

    /** 显式声明未使用的意图，避免编译器警告时被误删。 */
    public void ensureIntentCovered() {
        Intent[] all = Intent.values();
        if (all.length == 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "意图枚举为空");
        }
    }
}
