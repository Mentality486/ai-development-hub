package com.aihub.web.system;

import com.aihub.common.R;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.system.setting.SettingService;
import com.aihub.system.setting.entity.Setting;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统设置接口（当前就是「调度规则」页）。
 *
 * <p>只开放"改值"，不开放"加一项/删一项"：这些键和 {@code DispatchScorer} 里的代码
 * 是一一对应的，凭空多出来的键没人读（用户改完发现没效果），删掉内置键则直接让
 * 调度退回硬编码默认值（用户以为自己改了）。真需要新配置项时先改代码加读取逻辑，
 * 再放开这里的写入。
 */
@RestController
@RequestMapping("/api/settings")
public class SettingController {

    private final SettingService settingService;
    private final AuditService audit;
    private final com.aihub.system.audit.AuditRetentionJob retentionJob;

    public SettingController(SettingService settingService, AuditService audit,
                             com.aihub.system.audit.AuditRetentionJob retentionJob) {
        this.settingService = settingService;
        this.audit = audit;
        this.retentionJob = retentionJob;
    }

    /**
     * 列出设置。
     *
     * <p>顺带算出五项权重的合计与是否平衡：页面上要实时提示"合计 95，还差 5"，
     * 让前端自己加是重复实现，两处算法一旦不一致就会给用户错误的引导。
     */
    @GetMapping
    public R<Map<String, Object>> list(@RequestParam(required = false) String group) {
        List<Setting> items = (group == null || group.isBlank())
                ? settingService.listAll() : settingService.listByGroup(group);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("weights", weightsOf());
        data.put("dispatch", Map.of(
                "retryMax", settingService.intValue(SettingService.RETRY_MAX, 2),
                "timeoutMinutes", settingService.intValue(SettingService.TIMEOUT_MINUTES, 30),
                "queueMax", settingService.intValue(SettingService.QUEUE_MAX, 50)));
        // 系统配置页要显示"当前生效值"。有些项的实际生效值不等于表里的值
        // （比如保留天数配成 0 时后端按 180 兜底），直接回显 setting_val 会让用户
        // 以为系统真按 0 天在删。这组回显值走的是各模块真正读取的那个入口。
        data.put("effective", Map.of(
                "auditRetentionDays", retentionJob.retentionDays(),
                "approvalExpireMinutes", settingService.intValue(SettingService.APPROVAL_EXPIRE_MINUTES, 30),
                "agentRunTimeoutMinutes", settingService.intValue(SettingService.AGENT_RUN_TIMEOUT_MINUTES, 30),
                "memoryPerScope", settingService.intValue(SettingService.MEMORY_PER_SCOPE, 8),
                "memoryItemChars", settingService.intValue(SettingService.MEMORY_ITEM_CHARS, 500),
                "memoryTotalChars", settingService.intValue(SettingService.MEMORY_TOTAL_CHARS, 3000),
                // 自动沉淀：表里存 1/0，这里回布尔，页面上直接是一个开关
                "memoryAutoEnabled", settingService.boolValue(SettingService.MEMORY_AUTO_ENABLED, true),
                "memoryAutoMinChars", settingService.intValue(SettingService.MEMORY_AUTO_MIN_CHARS, 12),
                // 意图复核：同样是布尔项，回显"实际生效值"而不是表里的 '1'/'0'
                "intentLlmEnabled", settingService.boolValue(SettingService.INTENT_LLM_ENABLED, true)));
        return R.ok(data);
    }

    @PutMapping("/{key}")
    public R<Setting> update(@PathVariable String key, @RequestBody UpdateReq req) {
        Setting fresh = settingService.update(key, req.value(), currentUsername());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_RUNTIME, key,
                "修改设置「" + (fresh == null ? key : fresh.getLabel()) + "」为 " + req.value()
                        + "（原值 " + (req.oldValue() == null ? "-" : req.oldValue()) + "）");
        return R.ok(fresh);
    }

    /**
     * 一次性改五项权重。
     *
     * <p>为什么不能只留单个键的 PUT：想保持合计 100 重新分配（能力 40→50、负载 15→5），
     * 先改哪个都会卡在 110 或 90 的中间态，页面上永远点不成功。批量提交让"改前"和
     * "改后"两个状态各自合法，中间态不存在。
     */
    @PutMapping("/weights")
    public R<Map<String, Object>> updateWeights(@RequestBody WeightReq req) {
        Map<String, Setting> changed = settingService.updateWeights(req.values(), currentUsername());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", changed);
        data.put("weights", weightsOf());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_RUNTIME, "dispatch-weights",
                "调整调度权重为 " + req.values());
        return R.ok(data);
    }

    private Map<String, Object> weightsOf() {
        Map<String, Object> w = new LinkedHashMap<>();
        int cap = settingService.intValue(SettingService.W_CAPABILITY, 40);
        int success = settingService.intValue(SettingService.W_SUCCESS, 25);
        int load = settingService.intValue(SettingService.W_LOAD, 15);
        int pref = settingService.intValue(SettingService.W_PREFERENCE, 12);
        int cost = settingService.intValue(SettingService.W_COST, 8);
        w.put("capability", cap);
        w.put("success", success);
        w.put("load", load);
        w.put("preference", pref);
        w.put("cost", cost);
        w.put("total", cap + success + load + pref + cost);
        w.put("balanced", cap + success + load + pref + cost == 100);
        return w;
    }

    /** 前端提交时带上原值是为了审计里能看出"从多少改到多少"，不是校验用。 */
    public record UpdateReq(String value, String oldValue) {
    }

    public record WeightReq(Map<String, String> values) {
    }

    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof LoginUser u) {
            return u.username();
        }
        return "system";
    }
}
