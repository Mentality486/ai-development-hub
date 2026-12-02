package com.aihub.web.memory;

import com.aihub.common.R;
import com.aihub.memory.entity.Memory;
import com.aihub.memory.service.MemoryService;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.entity.AuditLog;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 记忆中心接口（需求"模块十一 记忆系统"）。
 *
 * <p>需求里有一条容易被忽略但很硬的要求：<b>"记忆写入必须支持人工查看、修改和删除"</b>。
 * 也就是说这不是一个只供 AI 内部使用的黑盒 —— 用户必须能看见 AI 到底记住了什么，
 * 并且能改掉记错的部分。这个 Controller 就是那个窗口。
 *
 * <p>另外两条约束落到代码里的地方：
 * <ul>
 *   <li>禁止写入凭据 → 校验在 {@link MemoryService} 里（不是这里），
 *       因为微信侧和脚本侧也会走同一个入口；</li>
 *   <li>记忆要能"导出成 Markdown"→ {@link #export()}。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/memories")
public class MemoryController {

    private final MemoryService memoryService;
    private final com.aihub.system.audit.AuditService audit;

    public MemoryController(MemoryService memoryService,
                            com.aihub.system.audit.AuditService audit) {
        this.memoryService = memoryService;
        this.audit = audit;
    }

    /**
     * 列表 + 分页 + 各层条数。
     *
     * <p>分布一次带回去，前端不用为一个小的统计数字再发一次请求。
     */
    @GetMapping
    public R<Map<String, Object>> list(@RequestParam(required = false) String scope,
                                       @RequestParam(required = false) String scopeKey,
                                       @RequestParam(required = false) String status,
                                       @RequestParam(required = false) String keyword,
                                       @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "20") int size) {
        List<Memory> items = memoryService.page(scope, scopeKey, status, keyword, page, size);
        long total = memoryService.count(scope, scopeKey, status, keyword);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", total);
        m.put("page", Math.max(1, page));
        m.put("size", Math.min(Math.max(1, size), 200));
        m.put("distribution", memoryService.distribution());
        // 把枚举的中文名一起给出来：前端维护一份翻译会和后端漂移
        m.put("scopeLabels", scopeLabels());
        return R.ok(m);
    }

    @GetMapping("/{id}")
    public R<Memory> detail(@PathVariable Long id) {
        return R.ok(memoryService.get(id));
    }

    @PostMapping
    public R<Memory> create(@RequestBody Memory body) {
        Memory m = memoryService.create(body, currentOperator());
        // 记忆会进 system prompt 影响 AI 的判断，写进去什么必须能追溯是谁写的
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_MEMORY, String.valueOf(m.getId()),
                "新增记忆[" + m.getScope() + "] " + m.getTitle());
        return R.ok(m, "已记住");
    }

    @PutMapping("/{id}")
    public R<Memory> update(@PathVariable Long id, @RequestBody Memory body) {
        Memory m = memoryService.update(id, body, currentOperator());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_MEMORY, String.valueOf(id),
                "修改记忆[" + m.getScope() + "] " + m.getTitle());
        return R.ok(m, "已保存");
    }

    /** 归档 —— 界面上默认操作。记忆是经验，一般不真删。 */
    @PostMapping("/{id}/archive")
    public R<Void> archive(@PathVariable Long id) {
        memoryService.archive(id, currentOperator());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_MEMORY, String.valueOf(id),
                "归档记忆 #" + id);
        return R.ok(null, "已归档");
    }

    @PostMapping("/{id}/restore")
    public R<Void> restore(@PathVariable Long id) {
        memoryService.restore(id, currentOperator());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_MEMORY, String.valueOf(id),
                "恢复记忆 #" + id);
        return R.ok(null, "已恢复");
    }

    /**
     * 物理删除。
     *
     * <p>不跟归档合并成一个接口：归档可逆、删除不可逆，混在一起迟早有人点错。
     */
    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        memoryService.delete(id, currentOperator());
        // 不可逆操作，审计里单独记 DELETE
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_MEMORY, String.valueOf(id),
                "彻底删除记忆 #" + id);
        return R.ok(null, "已彻底删除");
    }

    /**
     * 导出 Markdown。
     *
     * <p>直接以附件下载 —— 这个内容是要拿去存档或贴进别处的，
     * 包在 JSON 里还得用户自己再复制一遍。
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export() {
        String md = memoryService.exportMarkdown();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"memory.md\"")
                .contentType(new MediaType("text", "markdown", java.nio.charset.StandardCharsets.UTF_8))
                .body(md.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 预览：当前拼进系统提示词的样子。
     *
     * <p>这个比列表更重要 —— 列表展示的是"库里有什么"，
     * 这里展示的是"AI 实际会看到什么"（含截断与优先级）。两者不一致时，
     * 用户会困惑"明明记了为什么它不知道"，这个接口就是解释那个问题的。
     */
    @GetMapping("/preview")
    public R<Map<String, Object>> preview(@RequestParam(required = false) String userKey,
                                          @RequestParam(required = false) Long projectId,
                                          @RequestParam(required = false) String agentKey) {
        String text = memoryService.recall(userKey, projectId, agentKey);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", text);
        m.put("empty", text.isEmpty());
        m.put("chars", text.length());
        return R.ok(m);
    }

    private Map<String, String> scopeLabels() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(Memory.SCOPE_SYSTEM, "系统记忆");
        m.put(Memory.SCOPE_USER, "用户记忆");
        m.put(Memory.SCOPE_PROJECT, "项目记忆");
        m.put(Memory.SCOPE_AGENT, "Agent 记忆");
        m.put(Memory.SCOPE_TASK, "任务记忆");
        return m;
    }

    /** 从登录态取操作人，不接受前端自称 —— 记忆的改动要能追到人。 */
    private String currentOperator() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof LoginUser u) {
            return u.username();
        }
        return "UNKNOWN";
    }
}
