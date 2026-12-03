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
 * <p>会话上下文用内存 LRU 保存最近若干轮。刻意不落库：第一阶段先把"能对话、
 * 能派活"跑通，真正的会话持久化在 hub_conversation/hub_message 表，
 * 属于第六阶段微信接入时一起做，现在提前做会返工。
 */
@Service
public class CommandService {

    private static final Logger log = LoggerFactory.getLogger(CommandService.class);

    /** 每个会话保留的消息条数。太长会让 token 成本线性上涨，而且早期上下文信噪比很低。 */
    private static final int HISTORY_LIMIT = 20;

    /** 最多保留多少个会话。防止内存无上限增长。 */
    private static final int SESSION_LIMIT = 200;

    private final LlmClient llmClient;
    private final IdentityService identityService;
    private final LlmUsageRecorder usageRecorder;

    /** sessionKey → 消息列表。用 LinkedHashMap 的 accessOrder 实现 LRU。 */
    private final Map<String, List<LlmClient.Msg>> sessions =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<LlmClient.Msg>> eldest) {
                    return size() > SESSION_LIMIT;
                }
            };

    public CommandService(LlmClient llmClient, IdentityService identityService,
                          LlmUsageRecorder usageRecorder) {
        this.llmClient = llmClient;
        this.identityService = identityService;
        this.usageRecorder = usageRecorder;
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
        UNKNOWN
    }

    /** 意图判定结果。reason 用于在前端/日志里解释"为什么这么判"。 */
    public record IntentResult(Intent intent, String reason, String extracted) {}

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

        List<LlmClient.Msg> history = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        // 只取最近 HISTORY_LIMIT 条，且必须成对（user/assistant 交替），
        // 否则部分网关会因为"连续两条 user"报 400。
        int from = Math.max(0, history.size() - HISTORY_LIMIT);
        messages.addAll(history.subList(from, history.size()));
        messages.add(LlmClient.Msg.user(userText));

        String reply;
        long started = System.currentTimeMillis();
        try {
            LlmClient.Result r = llmClient.chatStream(provider, model, messages, null, 0.7, onDelta);
            reply = r.content();
            usageRecorder.success(LlmUsage.SCENE_STREAM, userId, projectId, sessionKey, r);
        } catch (RuntimeException e) {
            // 失败也要记账：上游可能已经算了一半再断，那笔钱是真花了的。
            usageRecorder.failure(LlmUsage.SCENE_STREAM, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }

        history.add(LlmClient.Msg.user(userText));
        history.add(LlmClient.Msg.assistant(reply));
        if (history.size() > HISTORY_LIMIT * 2) {
            history.subList(0, history.size() - HISTORY_LIMIT).clear();
        }
        return reply;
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

        List<LlmClient.Msg> history = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        int from = Math.max(0, history.size() - HISTORY_LIMIT);
        messages.addAll(history.subList(from, history.size()));
        messages.add(LlmClient.Msg.user(userText));

        long started = System.currentTimeMillis();
        LlmClient.Result r;
        try {
            r = llmClient.chat(provider, model, messages, null, 0.7);
            usageRecorder.success(LlmUsage.SCENE_ONESHOT, userId, projectId, sessionKey, r);
        } catch (RuntimeException e) {
            usageRecorder.failure(LlmUsage.SCENE_ONESHOT, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }
        history.add(LlmClient.Msg.user(userText));
        history.add(LlmClient.Msg.assistant(r.content()));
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

        List<LlmClient.Msg> history = sessions.computeIfAbsent(sessionKey, k -> new ArrayList<>());
        List<LlmClient.Msg> messages = new ArrayList<>();
        messages.add(LlmClient.Msg.system(
                identityService.buildSystemPrompt(id, userKey, projectId, agentKey)));
        int from = Math.max(0, history.size() - HISTORY_LIMIT);
        messages.addAll(history.subList(from, history.size()));
        boolean withImages = imageDataUrls != null && !imageDataUrls.isEmpty();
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
        } catch (RuntimeException e) {
            usageRecorder.failure(LlmUsage.SCENE_VISION, userId, projectId, sessionKey,
                    provider, model, System.currentTimeMillis() - started, e);
            throw e;
        }
        // 历史只记文本，并注明当时带了图，便于后续追问时模型知道上下文
        history.add(LlmClient.Msg.user(withImages ? userText + "（附 " + imageDataUrls.size() + " 张图片）" : userText));
        history.add(LlmClient.Msg.assistant(r.content()));
        return r.content();
    }

    /** 清空某个会话的上下文。用户说"我们重新开始"时用。 */
    public void reset(String sessionKey) {
        sessions.remove(sessionKey);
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
