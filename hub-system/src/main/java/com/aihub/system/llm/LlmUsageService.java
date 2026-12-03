package com.aihub.system.llm;

import com.aihub.system.mapper.LlmUsageMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用量看板的数据组装。
 *
 * <p>放在 hub-system 而不是 hub-monitor：hub-monitor 靠 {@code JdbcTemplate} 直接读各模块的表，
 * 而这里的数字需要跟着 {@link LlmUsage} 的口径走（哪些算缓存、哪些算失败），
 * 口径散在两个模块迟早会不一致 —— 那时候页面上会出现"总数 100、分组加起来 87"。
 *
 * <p>所有"某天没有数据"的日子都补齐 0。前端画柱状图时最怕缺数据点：
 * 缺了会被画成"那天没调用"，而实际是"那天没记录"，两者含义完全不同。
 */
@Service
public class LlmUsageService {

    private final LlmUsageMapper usageMapper;

    public LlmUsageService(LlmUsageMapper usageMapper) {
        this.usageMapper = usageMapper;
    }

    /**
     * 看板总览。
     *
     * @param days 统计最近多少天；null 或 &lt;=0 表示不限时间
     */
    public Map<String, Object> overview(Integer days) {
        int span = days == null || days <= 0 ? 0 : days;
        LocalDateTime since = span > 0 ? LocalDate.now().minusDays(span - 1L).atStartOfDay() : null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", span);
        out.put("since", since);

        Map<String, Object> totals = orEmpty(usageMapper.totals(since));
        out.put("totals", normalizeTotals(totals));
        out.put("byModel", listOf(usageMapper.byModel(since)));
        out.put("byScene", listOf(usageMapper.byScene(since)));
        out.put("byUser", listOf(usageMapper.byUser(since)));
        out.put("byDay", fillDays(usageMapper.byDay(span <= 0 ? 14 : Math.min(span, 90)), span <= 0 ? 14 : Math.min(span, 90)));
        return out;
    }

    /** 缓存命中率单独算：它是"省钱的地方"，和调用次数不是一个量级的概念，不适合塞进 totals。 */
    private Map<String, Object> normalizeTotals(Map<String, Object> totals) {
        Map<String, Object> m = new LinkedHashMap<>();
        long prompt = num(totals.get("promptTokens"));
        long cached = num(totals.get("cachedTokens"));
        long total = num(totals.get("totalTokens"));
        m.put("calls", num(totals.get("calls")));
        m.put("promptTokens", prompt);
        m.put("completionTokens", num(totals.get("completionTokens")));
        m.put("totalTokens", total);
        m.put("cachedTokens", cached);
        m.put("failures", num(totals.get("failures")));
        m.put("sessions", num(totals.get("sessions")));
        // 命中率的分母是 promptTokens：缓存只作用于输入，输出永远不可能命中。
        // 用 totalTokens 当分母会算出一个永远偏低、且随回答长度漂移的假数字。
        Double hit = prompt <= 0 ? null : Math.round(cached * 10000.0 / prompt) / 100.0;
        m.put("cacheHitRate", hit);
        m.put("cacheHitText", hit == null ? "—" : hit + "%");
        return m;
    }

    private List<Map<String, Object>> fillDays(List<Map<String, Object>> rows, int days) {
        Map<String, Map<String, Object>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> r : listOf(rows)) {
            byDay.put(String.valueOf(r.get("day")), r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (int i = days - 1; i >= 0; i--) {
            String day = today.minusDays(i).toString();
            Map<String, Object> hit = byDay.get(day);
            if (hit != null) {
                out.add(hit);
            } else {
                Map<String, Object> zero = new LinkedHashMap<>();
                zero.put("day", day);
                zero.put("calls", 0);
                zero.put("promptTokens", 0);
                zero.put("completionTokens", 0);
                zero.put("totalTokens", 0);
                out.add(zero);
            }
        }
        return out;
    }

    private static List<Map<String, Object>> listOf(List<Map<String, Object>> rows) {
        return rows == null ? List.of() : rows;
    }

    private static Map<String, Object> orEmpty(Map<String, Object> m) {
        return m == null ? Map.of() : m;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
