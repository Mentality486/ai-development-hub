package com.aihub.system.llm;

import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 规则拿不准的时候，问一次模型「这句话是要我干活，还是在问我事情」。
 *
 * <p><b>为什么需要它</b>：{@link CommandService#detect} 是纯关键词表，
 * 体检实测（见 {@code docs/系统体检报告.md} 的 S6）双向误判：
 * <ul>
 *   <li><b>把提问当成派活</b>：「为什么编译不过」「这个测试为什么失败」
 *       —— 里面有「编译」「测试」，于是建了一个任务、开了一个 worktree、
 *       拉起 Agent 去改代码。用户想问的是"为什么"，得到的是一次白花的编译。</li>
 *   <li><b>把派活当成聊天</b>：「看看 pms 最近有什么改动」「第一个问题修一下」
 *       —— 没有表里的动作词，于是回一段闲聊，什么也没做。
 *       这种静默吞掉比明确失败更难受：用户以为派下去了。</li>
 * </ul>
 * 关键词表再怎么补都是穷举，而这两类句子在真实对话里占多数，只能让模型判。
 *
 * <p><b>为什么不全部交给模型</b>：明确的命令（「把登录接口的返回改一下」）
 * 由规则判又快又稳，而且不花钱；模型偶尔会把明确命令判成闲聊。
 * 所以只有规则<b>真的犹豫</b>时才问 —— 见 {@code CommandService#isAmbiguous}。
 *
 * <p><b>失败一律回落到规则结果</b>：这是锦上添花的判定，
 * 模型超时/没钱/没配不该让一句话发不出去。用户最多是遇到一次误判，
 * 而不是发一条消息石沉大海。
 */
@Component
public class IntentJudge {

    private static final Logger log = LoggerFactory.getLogger(IntentJudge.class);

    /** 允许模型判出的三种。REMEMBER 不在其中 —— 那是明确的祈使句前缀，规则已判死。 */
    public static final String CHAT = "CHAT";
    public static final String QUERY = "QUERY";
    public static final String CREATE_TASK = "CREATE_TASK";

    /**
     * 提示词刻意写得像"分诊台"而不是"助手"：
     * 一旦让它自由发挥，它会开始回答问题本身（"这个编译错误通常是…"），
     * 而这里只要一个词。
     */
    private static final String SYSTEM_PROMPT = """
            你是一个意图分诊器。读用户对 AI 研发助手说的一句话，判断属于哪一类，只输出一个词：

            CREATE_TASK —— 用户要我动手改代码/跑构建/改配置。特征是有一个可落地的改动目标。
                例：「把登录接口的返回体加上 code 字段」「重构订单模块的库存计算」
                    「在 README 末尾加一行」「把那个空指针修掉」「重新跑一遍测试」
            QUERY —— 用户在问我一件事实：状态、进度、数量、某个任务/项目/Agent 现在怎么样。
                例：「任务跑完了吗」「现在有几个 Agent 在线」「TASK-10018 改了什么」
                    「pms 最近有什么改动」「刚才那个任务到哪一步了」
            CHAT —— 其余：提问原理、讨论方案、征求意见、寒暄、让我解释代码。
                例：「为什么编译不过」「这个方案行吗」「Java 21 的虚拟线程有什么坑」
                    「谢谢」「你好」

            拿不准时选 CHAT。判成 CREATE_TASK 的代价是白开一个 worktree、白跑一次编译、
            白花一次 Agent 调用；判成 CHAT 的代价只是用户再问一遍 —— 前者贵得多。

            要注意的坑：
            - 「为什么编译不过」里的「编译」是名词，不是让我去编译 → CHAT。
            - 「看看 pms 最近有什么改动」是在问事实，不是让我改 → QUERY。
            - 「修一下那个空指针」没有说改哪个文件，但意图明确是要改 → CREATE_TASK。
            - 「继续」这类省略句：只有在明显指代一个待办的改动时才是 CREATE_TASK，否则 CHAT。

            只输出 CHAT 或 QUERY 或 CREATE_TASK，不要标点、不要解释、不要引号。
            """;

    private final LlmClient llmClient;
    private final SettingReader settings;
    private final LlmUsageRecorder usageRecorder;

    public IntentJudge(LlmClient llmClient, SettingReader settings, LlmUsageRecorder usageRecorder) {
        this.llmClient = llmClient;
        this.settings = settings == null ? SettingReader.NONE : settings;
        this.usageRecorder = usageRecorder;
    }

    /** 兜底判定是否开着。关掉时完全走规则，不花这次调用。 */
    public boolean enabled() {
        return settings.boolValue(SettingKeys.INTENT_LLM_ENABLED, true);
    }

    /**
     * 让模型判一次意图。
     *
     * @param text 用户原话
     * @return CHAT / QUERY / CREATE_TASK；关掉、输入为空、调用失败、模型答非所问时返回 null
     */
    public String judge(String provider, String model, String text) {
        if (!enabled() || text == null || text.isBlank()) {
            return null;
        }
        long started = System.currentTimeMillis();
        try {
            LlmClient.Result r = llmClient.chat(provider, model, SYSTEM_PROMPT, text.trim());
            if (usageRecorder != null) {
                // sessionKey 传 null：意图判定不属于任何一段对话的上下文占用，
                // 挂上去会让"这段对话占多少 token"的读数被这次小调用污染。
                usageRecorder.success(LlmUsage.SCENE_INTENT, null, null, null, r);
            }
            return parse(r.content());
        } catch (RuntimeException e) {
            if (usageRecorder != null) {
                usageRecorder.failure(LlmUsage.SCENE_INTENT, null, null, null,
                        provider, model, System.currentTimeMillis() - started, e);
            }
            log.debug("意图判定调用失败，回落到规则结果：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 解析模型的回答。
     *
     * <p>三种脏输出都要吃下去：加了标点（{@code CREATE_TASK.}）、
     * 整句解释里含关键词（{@code 我判断是 CREATE_TASK}）、
     * 小写（{@code create_task}）。
     * 但<b>不做模糊匹配</b>：答不出这三个词就当没判出来，回落到规则。
     */
    static String parse(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
        // 先看整段是否就是那个词（最常见的情况）
        String bare = s.replaceAll("^[\"'「『*\\s]+|[\"'」』*\\s.。!！]+$", "");
        if (bare.equals(CHAT) || bare.equals(QUERY) || bare.equals(CREATE_TASK)) {
            return bare;
        }
        // CREATE_TASK 要先判：它包含 "TASK"，若先判别的会误伤
        if (s.contains(CREATE_TASK)) {
            return CREATE_TASK;
        }
        if (s.contains(QUERY)) {
            return QUERY;
        }
        if (s.contains(CHAT)) {
            return CHAT;
        }
        return null;
    }
}
