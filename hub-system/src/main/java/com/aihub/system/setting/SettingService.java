package com.aihub.system.setting;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.SettingKeys;
import com.aihub.system.setting.entity.Setting;
import com.aihub.system.setting.mapper.SettingMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统设置的读写与热生效。
 *
 * <p>为什么带缓存：调度器每 5 秒扫一次队列，每次都要读五个权重值。直接查库
 * 就是每 5 秒五次查询，而且权重在一次调度里被读到的值可能前后不一致（读第一个
 * 时是旧值、读第三个时别人刚改过）—— 用同一个快照才能保证一次调度用的是同一套规则。
 *
 * <p>为什么改完立刻刷缓存：这里的设置在页面上改完就该生效。如果等定时刷新，
 * 用户点完保存看到任务还是按老权重派，会以为没保存上。
 */
@Service
@RequiredArgsConstructor
public class SettingService {

    private static final Logger log = LoggerFactory.getLogger(SettingService.class);

    /** 调度权重键；五个合计必须等于 100。键名定义在 hub-common，写入方与读取方共用。 */
    public static final String W_CAPABILITY = SettingKeys.W_CAPABILITY;
    public static final String W_SUCCESS = SettingKeys.W_SUCCESS;
    public static final String W_LOAD = SettingKeys.W_LOAD;
    public static final String W_PREFERENCE = SettingKeys.W_PREFERENCE;
    public static final String W_COST = SettingKeys.W_COST;
    public static final String RETRY_MAX = SettingKeys.RETRY_MAX;
    public static final String TIMEOUT_MINUTES = SettingKeys.TIMEOUT_MINUTES;
    public static final String QUEUE_MAX = SettingKeys.QUEUE_MAX;
    public static final String AUDIT_RETENTION_DAYS = SettingKeys.AUDIT_RETENTION_DAYS;
    public static final String APPROVAL_EXPIRE_MINUTES = SettingKeys.APPROVAL_EXPIRE_MINUTES;
    public static final String AGENT_RUN_TIMEOUT_MINUTES = SettingKeys.AGENT_RUN_TIMEOUT_MINUTES;
    public static final String MEMORY_PER_SCOPE = SettingKeys.MEMORY_PER_SCOPE;
    public static final String MEMORY_ITEM_CHARS = SettingKeys.MEMORY_ITEM_CHARS;
    public static final String MEMORY_TOTAL_CHARS = SettingKeys.MEMORY_TOTAL_CHARS;
    public static final String MEMORY_AUTO_ENABLED = SettingKeys.MEMORY_AUTO_ENABLED;
    public static final String MEMORY_AUTO_MIN_CHARS = SettingKeys.MEMORY_AUTO_MIN_CHARS;
    /**
     * 意图复核开关。
     *
     * <p>读取方是 {@code hub-system} 的 {@code IntentJudge}，写入方是系统配置页。
     * 这里再导出一次是为了让 {@code SettingController} 能统一走
     * {@code SettingService.XXX} 这层门面，而不是每个控制器自己 import
     * {@code SettingKeys} —— 两种写法混用久了，总有人写错一个键名然后
     * 页面显示"已保存"而实际读的还是默认值。
     */
    public static final String INTENT_LLM_ENABLED = SettingKeys.INTENT_LLM_ENABLED;

    private static final List<String> WEIGHT_KEYS = List.of(
            W_CAPABILITY, W_SUCCESS, W_LOAD, W_PREFERENCE, W_COST);

    /** 权重合计必须等于它，否则优先级算出来不可比。 */
    private static final int WEIGHT_TOTAL = 100;

    private final SettingMapper mapper;

    private final Map<String, Setting> cache = new ConcurrentHashMap<>();

    @PostConstruct
    public void reload() {
        try {
            List<Setting> all = mapper.selectAll();
            Map<String, Setting> next = new LinkedHashMap<>();
            for (Setting s : all) {
                next.put(s.getSettingKey(), s);
            }
            cache.clear();
            cache.putAll(next);
            log.info("系统设置已载入 {} 项", next.size());
        } catch (RuntimeException e) {
            // 表还没建（迁移未执行）时不要拖垮启动：调用方都有默认值兜底。
            log.warn("载入系统设置失败，将使用内置默认值：{}", e.toString());
        }
    }

    public List<Setting> listAll() {
        return mapper.selectAll();
    }

    public List<Setting> listByGroup(String group) {
        return mapper.selectByGroup(group);
    }

    public int intValue(String key, int fallback) {
        Setting s = cache.get(key);
        if (s == null || s.getSettingVal() == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(s.getSettingVal().trim());
        } catch (NumberFormatException e) {
            log.warn("设置 {} 的值 {} 不是整数，按默认值 {} 处理", key, s.getSettingVal(), fallback);
            return fallback;
        }
    }

    public boolean boolValue(String key, boolean fallback) {
        Setting s = cache.get(key);
        if (s == null || s.getSettingVal() == null) {
            return fallback;
        }
        String v = s.getSettingVal().trim();
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    /**
     * 改一项设置。
     *
     * <p>校验三件事，缺一件都会让坏值悄悄进入调度：
     * <ol>
     *   <li>值能按 {@code val_type} 解析成数字（存进去一个"abc"给权重，下次调度就崩）；</li>
     *   <li>落在 min/max 之间；</li>
     *   <li>如果是五个权重之一，改完之后五项合计必须还是 100。</li>
     * </ol>
     *
     * <p>第三条不能放宽成"1~100 之间就行"：权重是相对值，合计 60 时所有候选分数
     * 都被压低 40%，看起来和合计 100 时排序一样，但一旦和"新 Agent 按 60% 计"的
     * 兜底混在一起，相对关系就乱了。
     *
     * <p><b>但单个键的严格校验有一个致命后果</b>：想在保持合计 100 的前提下重新分配
     * 权重（比如能力 40→50、负载 15→5），无论先改哪一个，中间那一步的合计都必然是
     * 110 或 90 —— 于是永远改不成。这是写测试时才发现的：功能"能用"但"没法用"。
     * 所以页面上改权重走 {@link #updateWeights} 批量提交，单个键的入口只用于
     * 非权重项，以及"恰好合计仍是 100"的微调。
     */
    public Setting update(String key, String rawValue, String operator) {
        Setting existing = requireSetting(key);
        String value = rawValue == null ? "" : rawValue.trim();
        BigDecimal numeric = parseNumeric(existing, value);

        if (WEIGHT_KEYS.contains(key) && numeric != null) {
            int sum = 0;
            for (String k : WEIGHT_KEYS) {
                if (k.equals(key)) {
                    sum += numeric.intValue();
                } else {
                    sum += intValue(k, 0);
                }
            }
            if (sum != WEIGHT_TOTAL) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "五项权重合计必须是 " + WEIGHT_TOTAL + "，按这次的取值合计为 " + sum
                                + "。请到「调度规则」页一次性调整各项（" + weightsHint(key, numeric.intValue()) + "）");
            }
        }
        return write(existing, value, operator);
    }

    /**
     * 一次性改五项权重，整体校验。
     *
     * <p>为什么必须有这个方法：见 {@link #update} 的说明 —— 逐项提交时中间态必然
     * 破坏合计 100。批量提交让"改之前"和"改之后"两个状态各自合法，中间态不存在。
     *
     * <p>传 null 或空串的项保持原值，这样页面可以只提交改动过的项。
     */
    public Map<String, Setting> updateWeights(Map<String, String> values, String operator) {
        if (values == null || values.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "没有要修改的权重");
        }
        Map<String, String> resolved = new LinkedHashMap<>();
        int sum = 0;
        for (String k : WEIGHT_KEYS) {
            Setting existing = requireSetting(k);
            String raw = values.get(k);
            String value = (raw == null || raw.isBlank())
                    ? String.valueOf(intValue(k, 0))
                    : raw.trim();
            BigDecimal numeric = parseNumeric(existing, value);
            sum += numeric.intValue();
            resolved.put(k, value);
        }
        if (sum != WEIGHT_TOTAL) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "五项权重合计必须是 " + WEIGHT_TOTAL + "，按这次的取值合计为 " + sum);
        }
        Map<String, Setting> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : resolved.entrySet()) {
            out.put(e.getKey(), write(requireSetting(e.getKey()), e.getValue(), operator));
        }
        log.info("调度权重由 {} 一次性调整为 {}，合计 {}", operator, resolved, sum);
        return out;
    }

    private Setting requireSetting(String key) {
        Setting existing = mapper.selectByKey(key);
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "没有这个设置项：" + key);
        }
        return existing;
    }

    /** 按 val_type 解析并校验上下限，返回数值（非数值类型返回 null）。 */
    private BigDecimal parseNumeric(Setting existing, String value) {
        String type = existing.getValType() == null ? Setting.TYPE_STRING : existing.getValType();
        if (!Setting.TYPE_INT.equals(type) && !Setting.TYPE_DECIMAL.equals(type)) {
            return null;
        }
        if (value.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "「" + existing.getLabel() + "」不能为空");
        }
        BigDecimal numeric;
        try {
            numeric = new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "「" + existing.getLabel() + "」要填数字，收到的是：" + value);
        }
        if (existing.getMinVal() != null && numeric.compareTo(existing.getMinVal()) < 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "「" + existing.getLabel() + "」不能小于 " + trim(existing.getMinVal()));
        }
        if (existing.getMaxVal() != null && numeric.compareTo(existing.getMaxVal()) > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "「" + existing.getLabel() + "」不能大于 " + trim(existing.getMaxVal()));
        }
        return numeric;
    }

    private Setting write(Setting existing, String value, String operator) {
        String key = existing.getSettingKey();
        mapper.updateValue(key, value, operator == null ? "" : operator);
        Setting fresh = mapper.selectByKey(key);
        if (fresh != null) {
            cache.put(key, fresh);
        }
        log.info("设置 {} 由 {} 改为 {}", key, operator, value);
        return fresh;
    }

    /** 生成"还差多少"的提示，让用户知道该去调哪一项，而不是自己算。 */
    private String weightsHint(String changedKey, int changedValue) {
        int others = 0;
        for (String k : WEIGHT_KEYS) {
            if (!k.equals(changedKey)) {
                others += intValue(k, 0);
            }
        }
        int diff = WEIGHT_TOTAL - others - changedValue;
        if (diff == 0) {
            return "已平衡";
        }
        String sign = diff > 0 ? "再加 " : "再减 ";
        return sign + Math.abs(diff) + " 到其它任意一项";
    }

    private static String trim(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }
}
