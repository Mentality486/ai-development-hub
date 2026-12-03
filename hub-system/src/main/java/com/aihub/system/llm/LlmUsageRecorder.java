package com.aihub.system.llm;

import com.aihub.system.mapper.LlmModelOptionMapper;
import com.aihub.system.mapper.LlmUsageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型用量记录器。
 *
 * <p>为什么单独一个类而不是在 {@link CommandService} 里写 insert：
 * 四个入口（流式、非流式、看图、自检）都要记，写四遍必然有一处漏字段；
 * 而且"记录用量"和"组织对话"是两个职责，混在一起会让 CommandService
 * 越来越难读。
 *
 * <p><b>所有方法都吞异常</b>：记录统计失败绝不能影响正在进行的对话。
 * 用户问一句话，回答成功、日志表少一行，是可以接受的；
 * 回答因为"日志写不进去"而失败，是不可接受的。
 */
@Service
public class LlmUsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(LlmUsageRecorder.class);

    /** 错误信息入库前截断。列宽 512，留点余量给截断标记。 */
    private static final int MAX_ERROR = 500;

    private final LlmUsageMapper usageMapper;
    private final LlmModelOptionMapper modelOptionMapper;

    /**
     * 每个会话最近一次的调用结果，只留在内存。
     *
     * <p>为什么不用查库：<b>落库是异步于本次响应的</b>。调用方（WeClaw 之类）
     * 拿到响应就要立刻读取 usage 来记账，这时候去查库，读到的可能是上一条 ——
     * 实测表现为"prompt_tokens 对得上、completion_tokens 永远是 0"，
     * 这种半对的数据比全错更难发现。
     *
     * <p>LRU 上限 500：这只是给即时响应用的缓存，历史数据在库里，丢掉不影响统计。
     */
    private final Map<String, LlmClient.Result> lastResults =
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, LlmClient.Result> eldest) {
                    return size() > 500;
                }
            };

    public LlmUsageRecorder(LlmUsageMapper usageMapper, LlmModelOptionMapper modelOptionMapper) {
        this.usageMapper = usageMapper;
        this.modelOptionMapper = modelOptionMapper;
    }

    /** 该会话最近一次调用的结果；没有则 null。 */
    public LlmClient.Result lastResult(String sessionKey) {
        if (sessionKey == null) {
            return null;
        }
        synchronized (lastResults) {
            return lastResults.get(sessionKey);
        }
    }

    /**
     * 记一次成功调用。
     *
     * @param scene {@link LlmUsage#SCENE_STREAM} 等常量
     */
    public void success(String scene, Long userId, Long projectId, String sessionKey, LlmClient.Result r) {
        if (r == null) {
            return;
        }
        write(scene, userId, projectId, sessionKey, r.provider(), r.model(),
                r.promptTokens(), r.completionTokens(), r.cachedTokens(), r.durationMs(), true, null);
    }

    /**
     * 记一次失败调用。
     *
     * <p>失败也要记：花了钱却报错的请求（比如上游已经生成了几千 token 再超时）
     * 不出现在账上，用户就会觉得"明明没聊几句，额度怎么没了"。
     * 这时候拿不到 usage，token 记 0，但时间、模型、错误原文都在。
     */
    public void failure(String scene, Long userId, Long projectId, String sessionKey,
                        String provider, String model, long durationMs, Throwable error) {
        write(scene, userId, projectId, sessionKey, provider, model,
                0, 0, 0, durationMs, false, error == null ? null : error.getMessage());
    }

    private void write(String scene, Long userId, Long projectId, String sessionKey,
                       String provider, String model,
                       int promptTokens, int completionTokens, int cachedTokens,
                       long durationMs, boolean ok, String error) {
        try {
            if (ok && sessionKey != null) {
                synchronized (lastResults) {
                    lastResults.put(sessionKey, new LlmClient.Result(null, provider, model,
                            promptTokens, completionTokens, cachedTokens, durationMs));
                }
            }
            // 全部为 0 且成功：说明上游没返回 usage（不支持 include_usage 的网关）。
            // 这种行记下来只会污染"平均每次多少 token"的统计，直接跳过。
            if (ok && promptTokens == 0 && completionTokens == 0) {
                log.debug("上游未返回 usage，跳过记录 scene={} model={}", scene, model);
                return;
            }
            LlmUsage u = new LlmUsage();
            u.setProvider(blankTo(provider, "default"));
            u.setModel(blankTo(model, "unknown"));
            u.setScene(scene);
            u.setUserId(userId);
            u.setProjectId(projectId);
            u.setSessionKey(sessionKey);
            u.setPromptTokens(promptTokens);
            u.setCompletionTokens(completionTokens);
            u.setTotalTokens(promptTokens + completionTokens);
            u.setCachedTokens(cachedTokens);
            u.setContextWindow(contextWindow(provider, model));
            u.setDurationMs(durationMs);
            u.setOk(ok ? 1 : 0);
            u.setError(error == null ? null : abbreviate(error));
            usageMapper.insert(u);
        } catch (RuntimeException e) {
            // 只 warn 不上抛。表没建好（迁移没跑）时也不能让对话挂掉。
            log.warn("记录大模型用量失败（不影响对话）：{}", e.getMessage());
        }
    }

    /** 模型能装多少 token。没登记过就是 null —— 前端据此不画占比，而不是画个假进度条。 */
    private Integer contextWindow(String provider, String model) {
        try {
            return modelOptionMapper.contextWindow(provider, model);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 这段对话当前的上下文长度：优先取内存里最近一次的实测值，没有才回落到库里。 */
    public Map<String, Object> sessionContext(String sessionKey) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionKey", sessionKey);
        LlmClient.Result fresh = lastResult(sessionKey);
        if (fresh != null) {
            m.put("known", true);
            m.put("promptTokens", fresh.promptTokens());
            m.put("completionTokens", fresh.completionTokens());
            m.put("cachedTokens", fresh.cachedTokens());
            m.put("model", fresh.model());
            m.put("contextWindow", contextWindow(fresh.provider(), fresh.model()));
            m.put("ratio", ratio(fresh.promptTokens(), contextWindow(fresh.provider(), fresh.model())));
            return m;
        }
        try {
            Map<String, Object> last = usageMapper.lastOfSession(sessionKey);
            if (last == null) {
                m.put("known", false);
                return m;
            }
            m.put("known", true);
            m.put("promptTokens", num(last.get("promptTokens")));
            m.put("contextWindow", last.get("contextWindow"));
            m.put("model", last.get("model"));
            m.put("at", last.get("createdAt"));
            m.put("ratio", ratio(num(last.get("promptTokens")), num(last.get("contextWindow"))));
        } catch (RuntimeException e) {
            m.put("known", false);
            m.put("error", e.getMessage());
        }
        return m;
    }

    /** 占用百分比，保留一位小数；分母未知时返回 null（前端不画）。 */
    public static Double ratio(long used, long window) {
        if (window <= 0) {
            return null;
        }
        return Math.round(used * 1000.0 / window) / 10.0;
    }

    public List<Map<String, Object>> recent(int limit) {
        return usageMapper.recent(Math.max(1, Math.min(limit, 200)));
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String blankTo(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }

    private static String abbreviate(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= MAX_ERROR ? t : t.substring(0, MAX_ERROR) + "…";
    }
}
