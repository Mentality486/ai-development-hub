package com.aihub.web.system;

import com.aihub.common.R;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 操作日志接口（需求"模块十 Web 后台"第 14 项）。
 *
 * <p>这个页面要能回答三个问题：
 * <ol>
 *   <li><b>谁动了什么</b> —— 按人、按对象、按动作筛；</li>
 *   <li><b>有没有被拒的</b> —— DENIED 单独一档，连续被拒往往说明有人在试探边界，
 *       或者某条策略配太严挡住了正常工作流；</li>
 *   <li><b>最近整体情况</b> —— 概览里的分布和 TOP 被拒，用来判断"要不要看下去"。</li>
 * </ol>
 *
 * <p><b>只读</b>。没有任何修改或删除接口 —— 审计日志能被改就等于没有审计。
 */
@RestController
@RequestMapping("/api/audit")
public class AuditController {

    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 分页列表。
     *
     * @param date 便捷参数：只看某一天（配合前端日期选择器）。给了它就不用再传 from/to。
     */
    @GetMapping
    public R<Map<String, Object>> list(
            @RequestParam(required = false) String operator,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {

        LocalDateTime f = from;
        LocalDateTime t = to;
        if (date != null) {
            f = date.atStartOfDay();
            t = date.plusDays(1).atStartOfDay();
        }

        AuditService.Page p = auditService.page(operator, targetType, targetId, action,
                result, keyword, f, t, page, size);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", p.items());
        m.put("total", p.total());
        m.put("page", p.page());
        m.put("size", p.size());
        // 当前页出现过的操作人，用来做"按人筛"的快捷下拉
        m.put("operators", distinct(p.items(), AuditLog::getOperator));
        // 标签随列表一起下发：表格每行都要显示中文动作名，
        // 让前端为此再单独请求一次 overview 是白等一个来回。
        m.put("actionLabels", ACTION_LABELS);
        m.put("targetLabels", TARGET_LABELS);
        m.put("resultLabels", RESULT_LABELS);
        return R.ok(m);
    }

    /** 概览：近 N 天按动作/按结果的分布，以及被拒绝最多的 TOP 5。 */
    @GetMapping("/overview")
    public R<Map<String, Object>> overview(@RequestParam(defaultValue = "7") int days) {
        Map<String, Object> m = new LinkedHashMap<>(auditService.overview(days));
        m.put("actionLabels", ACTION_LABELS);
        m.put("targetLabels", TARGET_LABELS);
        m.put("resultLabels", RESULT_LABELS);
        return R.ok(m);
    }

    /** 单条详情。列表里没有 detail 全文，展开时才取。 */
    @GetMapping("/{id}")
    public R<AuditLog> detail(@PathVariable Long id) {
        // 只读接口，直接走 Service 的分页查询拿不到单条，这里用 mapper 语义的 page 简化：
        // 实际上单条查询不需要复杂条件，交给 Service 暴露的方法更干净。
        return R.ok(auditService.findOne(id));
    }

    private static List<String> distinct(List<AuditLog> items,
                                         java.util.function.Function<AuditLog, String> f) {
        return items.stream().map(f).filter(s -> s != null && !s.isBlank()).distinct().toList();
    }

    /** 中文名映射放在后端，前端不用自己维护一套翻译（改文案只改一处）。 */
    private static final Map<String, String> ACTION_LABELS = Map.ofEntries(
            Map.entry("CREATE", "新建"),
            Map.entry("UPDATE", "修改"),
            Map.entry("DELETE", "删除"),
            Map.entry("EXECUTE", "执行"),
            Map.entry("APPROVE", "批准"),
            Map.entry("REJECT", "驳回"),
            Map.entry("CANCEL", "取消"),
            Map.entry("RETRY", "重试"),
            Map.entry("LOGIN", "登录"),
            Map.entry("LOGOUT", "登出"),
            Map.entry("EXPORT", "导出"));

    private static final Map<String, String> TARGET_LABELS = Map.ofEntries(
            Map.entry("TASK", "任务"),
            Map.entry("AGENT", "Agent"),
            Map.entry("PROJECT", "项目"),
            Map.entry("CHANNEL", "微信通道"),
            Map.entry("MEMORY", "记忆"),
            Map.entry("APPROVAL", "审批单"),
            Map.entry("PROVIDER", "模型接入点"),
            Map.entry("IDENTITY", "AI 身份"),
            Map.entry("USER", "用户"),
            Map.entry("RUNTIME", "运行环境"));

    private static final Map<String, String> RESULT_LABELS = Map.of(
            "SUCCESS", "成功",
            "FAILED", "失败",
            "DENIED", "被拒绝");
}
