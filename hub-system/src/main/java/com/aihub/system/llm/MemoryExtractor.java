package com.aihub.system.llm;

import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从一轮对话里提炼「以后还用得上」的一句话。
 *
 * <p><b>为什么要它</b>：原来只有「记住 XXX」这条前缀会写记忆，其余对话一律不记。
 * 用户说「我在做订单模块重构，版本 v3.2，库存那块别动」，这句话有长期价值，
 * 但因为是陈述句不是祈使句，下一轮就丢了 —— 用户得自己发现「它怎么又忘了」，
 * 而且不知道该怪谁。
 *
 * <p><b>为什么不直接把用户原话存下来</b>（那样省一次模型调用）：
 * 闲聊里九成的话是「帮我看下这个」「好」「继续」，直接存会把记忆表塞满噪音。
 * 而记忆是拼进系统提示词的，噪音多了就会把真正的偏好挤出去 ——
 * 记忆召回窗口只有 {@code memory.recall.per-scope} 条（默认 8），
 * 挤出去之后的表现是「我明明让它记住过」，比不记更糟。
 * 所以宁可多花一次小调用，只存提炼过的一句。
 *
 * <p><b>成本控制</b>：三个闸 ——
 * <ol>
 *   <li>{@code memory.auto.enabled} 关掉就完全不提炼；</li>
 *   <li>用户这句短于 {@code memory.auto.min-chars} 直接跳过（「好」「继续」提炼不出东西）；</li>
 *   <li>模型判断没有值得记的就回 {@code NONE}，不改写记忆表。</li>
 * </ol>
 *
 * <p><b>失败一律静默</b>：这是用户没要求过的动作，它失败了不该出现在对话里。
 */
@Component
public class MemoryExtractor {

    private static final Logger log = LoggerFactory.getLogger(MemoryExtractor.class);

    /** 模型认为"没什么值得记的"时应该回这个。 */
    private static final String NOTHING = "NONE";

    /** 提炼出来的东西超过这个长度就截断：记忆是进提示词的，不是文档库。 */
    private static final int MAX_CHARS = 120;

    /** 最近存过什么，用来挡住"同一件事每轮都存一遍"。key = userKey，value = 指纹队列。 */
    private static final int RECENT_LIMIT = 200;
    private final Map<String, List<String>> recent = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) {
            return size() > RECENT_LIMIT;
        }
    };

    private static final String SYSTEM_PROMPT = """
            你是一个记忆整理器。读下面一轮对话，判断其中有没有「以后还用得上」的信息。

            值得记的：用户的长期偏好（语气、格式、技术栈选择）、项目事实（版本、模块名、
                       约定、截止时间）、明确的边界（不许动哪块、必须走什么流程）。
            不值得记的：一次性的请求（帮我看下这个文件）、客套话、AI 自己说的话、
                       已经在别处确定的常识。

            只输出一行，不要解释、不要前缀、不要引号：
            - 如果有值得记的，输出一句陈述句，以「用户」或「这个项目」开头，不超过 60 字。
            - 如果没有任何值得记的，只输出 NONE。

            不要记录密码、Token、密钥、连接串 —— 即使对话里提到了。
            """;

    private final LlmClient llmClient;
    private final SettingReader settings;
    /**
     * 记账用。提炼是一次真实的上游调用，钱是真花了的 —— 不记账的话，
     * 用户看到"这个月对话没几次但账单偏高"，而系统里查不到原因。
     */
    private final LlmUsageRecorder usageRecorder;

    public MemoryExtractor(LlmClient llmClient, SettingReader settings,
                           LlmUsageRecorder usageRecorder) {
        this.llmClient = llmClient;
        this.settings = settings == null ? SettingReader.NONE : settings;
        this.usageRecorder = usageRecorder;
    }

    /** 自动沉淀是否开着。关掉时连"要不要提炼"的判断都不做。 */
    public boolean enabled() {
        return settings.boolValue(SettingKeys.MEMORY_AUTO_ENABLED, true);
    }

    /**
     * 试着从这一轮里提炼一条记忆。
     *
     * @return 提炼出的一句话；没有值得记的、被关掉、或调用失败时返回 null
     */
    public String extract(String provider, String model, String userKey, String userText, String reply) {
        if (!enabled() || userKey == null || userKey.isBlank()) {
            return null;
        }
        String ask = userText == null ? "" : userText.trim();
        int minChars = settings.intValue(SettingKeys.MEMORY_AUTO_MIN_CHARS, 12);
        if (ask.length() < minChars) {
            // 「好」「继续」「嗯」这类。提炼不出东西，白花一次调用。
            return null;
        }
        String answer = reply == null ? "" : reply.trim();
        String userPrompt = "用户说：\n" + truncate(ask, 2000)
                + (answer.isEmpty() ? "" : "\n\nAI 回答：\n" + truncate(answer, 800));

        String raw;
        long started = System.currentTimeMillis();
        try {
            LlmClient.Result r = llmClient.chat(provider, model, SYSTEM_PROMPT, userPrompt);
            raw = r.content();
            if (usageRecorder != null) {
                // sessionKey 传 null：提炼不属于任何一段对话，挂在对话上会让
                // "这段对话占多少上下文"的读数被这次后台调用污染
                usageRecorder.success(LlmUsage.SCENE_REMEMBER, null, null, null, r);
            }
        } catch (RuntimeException e) {
            if (usageRecorder != null) {
                usageRecorder.failure(LlmUsage.SCENE_REMEMBER, null, null, null,
                        provider, model, System.currentTimeMillis() - started, e);
            }
            // 提炼失败不该影响对话本身 —— 它是在回答已经发出去之后才跑的
            log.debug("自动沉淀的提炼调用失败（userKey={}）：{}", userKey, e.getMessage());
            return null;
        }
        return clean(userKey, raw);
    }

    /**
     * 清洗模型的输出，并挡掉重复。
     *
     * <p>要处理三种脏输出：模型不听话加了「记忆：」前缀、回了 NONE 的变体、
     * 以及跟最近存过的那条几乎一样（同一件事说了五遍就存五条，召回窗口立刻满）。
     */
    private String clean(String userKey, String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        // 去掉整段的引号与 markdown 强调，模型很爱加这些
        s = s.replaceAll("^[\"'「『*]+", "").replaceAll("[\"'」』*]+$", "").trim();
        // 去掉可能的前缀
        s = s.replaceAll("^(记忆|值得记的|要点|结论)\\s*[:：]\\s*", "").trim();
        if (s.isEmpty() || s.equalsIgnoreCase(NOTHING) || s.startsWith(NOTHING)) {
            return null;
        }
        // 多行时只要第一行：模型的"一句陈述句"经常后面跟一段解释
        int nl = s.indexOf('\n');
        if (nl > 0) {
            s = s.substring(0, nl).trim();
        }
        if (s.length() > MAX_CHARS) {
            s = s.substring(0, MAX_CHARS) + "…";
        }
        if (s.length() < 4) {
            return null;
        }
        String fingerprint = fingerprint(s);
        List<String> seen = recent.computeIfAbsent(userKey, k -> new ArrayList<>());
        if (seen.contains(fingerprint)) {
            return null;
        }
        seen.add(fingerprint);
        if (seen.size() > 50) {
            seen.remove(0);
        }
        return s;
    }

    /**
     * 指纹：去掉空白与标点后取前 40 字。
     *
     * <p>不用哈希：这里只需要判断"是不是几乎同一句话"，
     * 而且调试时想直接看出撞的是哪一条。
     */
    private static String fingerprint(String s) {
        String t = s.replaceAll("[\\s\\p{Punct}，。：；！？、「」『』（）]", "");
        return t.length() <= 40 ? t : t.substring(0, 40);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
