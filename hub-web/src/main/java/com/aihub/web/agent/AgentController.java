package com.aihub.web.agent;

import com.aihub.agent.discovery.AgentDiscoveryService;
import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.service.AgentQueryService;
import com.aihub.common.R;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 注册中心 API。发现是重操作（真实拉起 ACP 子进程），因此只开放 POST 显式触发。 */
@RestController
@RequestMapping("/api/agents")
public class AgentController {

    private final AgentQueryService queryService;
    private final AgentDiscoveryService discoveryService;
    private final AuditService audit;

    public AgentController(AgentQueryService queryService, AgentDiscoveryService discoveryService,
                           AuditService audit) {
        this.queryService = queryService;
        this.discoveryService = discoveryService;
        this.audit = audit;
    }

    @GetMapping
    public R<Map<String, Object>> list() {
        List<AgentRegistry> agents = queryService.list();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", agents.stream().map(this::toView).toList());
        data.put("summary", queryService.summary());
        return R.ok(data);
    }

    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        AgentRegistry a = queryService.getById(id);
        Map<String, Object> data = toView(a);
        data.put("capabilities", queryService.capabilities(id));
        data.put("history", queryService.history(id, 20));
        return R.ok(data);
    }

    /** 全量重新发现。串行执行，避免同时拉起多个 ACP 子进程。 */
    @PostMapping("/discover")
    public R<List<AgentDiscoveryService.DiscoveryOutcome>> discover() {
        return R.ok(discoveryService.discoverAll(), "发现完成");
    }

    /** 单个 Agent 健康检查 = 重新探一次（包含认证与 ACP 握手）。 */
    @PostMapping("/{id}/health-check")
    public R<AgentDiscoveryService.DiscoveryOutcome> healthCheck(@PathVariable Long id) {
        AgentRegistry a = queryService.getById(id);
        return R.ok(discoveryService.discoverOne(a), "检查完成");
    }

    @GetMapping("/{id}/capabilities")
    public R<List<AgentCapability>> capabilities(@PathVariable Long id) {
        queryService.getById(id);
        return R.ok(queryService.capabilities(id));
    }

    /** 能力矩阵：按能力码聚合三个 Agent 的权重，页面直接渲染表格。 */
    @GetMapping("/capabilities/matrix")
    public R<List<Map<String, Object>>> capabilityMatrix() {
        return R.ok(queryService.capabilityMatrix());
    }

    @PutMapping("/{id}/capabilities/{capabilityId}")
    public R<Void> updateWeight(@PathVariable Long id, @PathVariable Long capabilityId,
                                @RequestBody WeightRequest req) {
        queryService.updateCapabilityWeight(id, capabilityId, req.getWeight());
        // 能力权重直接决定调度器把任务派给谁，改它等于改"这个活谁干"，必须留痕
        AgentRegistry a = queryService.getById(id);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_AGENT, a.getAgentKey(),
                "调整能力权重：capabilityId=" + capabilityId + " → " + req.getWeight());
        return R.ok(null, "已保存");
    }

    /**
     * 启用/停用。
     *
     * <p>启用时会立刻做一次健康检查，而不是让用户再点一次"检查"——停用再启用本来就是
     * "把它拉回来"这一个意图，分两步操作纯属多余。检查失败也不回滚启用状态：
     * 启用是一个意愿，能不能干活是另一件事，页面会显示真实状态。
     */
    @PostMapping("/{id}/enabled")
    public R<Map<String, Object>> setEnabled(@PathVariable Long id, @RequestBody EnabledRequest req) {
        boolean enabled = Boolean.TRUE.equals(req.getEnabled());
        queryService.setEnabled(id, enabled);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", enabled);
        // 停用等于"以后别让它接活"，是很强的动作，单独记一条
        AgentRegistry target = queryService.getById(id);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_AGENT, target.getAgentKey(),
                (enabled ? "启用" : "停用") + "了 Agent " + target.getDisplayName());
        if (enabled) {
            // 重新上线必须验证，否则又回到"页面显示在线、实际干不了活"的老问题。
            AgentRegistry a = queryService.getById(id);
            AgentDiscoveryService.DiscoveryOutcome outcome = discoveryService.discoverOne(a);
            data.put("status", outcome.status());
            data.put("error", outcome.error());
            data.put("checks", outcome.checks());
            return R.ok(data, "已启用并完成检查");
        }
        return R.ok(data, "已停用");
    }

    /**
     * 给单个 Agent 换模型。
     *
     * <p>传 {@code {"model": null}} 或空串表示恢复"跟随全局默认"。
     * 换模型会重建该 Agent 的 ACP 子进程——模型是在拉起进程时注入的，不重建就不生效。
     */
    @PostMapping("/{id}/model")
    public R<Map<String, Object>> setModel(@PathVariable Long id, @RequestBody ModelRequest req) {
        queryService.setModel(id, req.getModel());
        AgentRegistry a = queryService.getById(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentKey", a.getAgentKey());
        data.put("modelOverride", a.getModelOverride());
        data.put("model", queryService.effectiveModel(a));
        // 换模型直接影响产出质量与费用，记下"谁把哪个 Agent 从什么模型换成了什么模型"
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_AGENT, a.getAgentKey(),
                "切换模型：" + a.getAgentKey() + " → " + queryService.effectiveModel(a));
        return R.ok(data, "已切换");
    }

    /** 可选模型清单，供下拉框使用。放这里而不是单独一个页面接口，是因为它只服务于 Agent 配置。 */
    @GetMapping("/models")
    public R<Map<String, Object>> models() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", queryService.modelOptions());
        data.put("defaultModel", queryService.defaultModel());
        return R.ok(data);
    }

    /**
     * 改信任级别：决定这个 Agent 的哪些动作还需要人点一下。
     *
     * <p>这是"降低监管"的开关，比换模型更需要留痕 —— 调成 TRUSTED 之后，
     * 它删文件、起停容器都不再问人。出问题时得能查出是谁、什么时候调的。
     */
    @PostMapping("/{id}/trust-level")
    public R<Map<String, Object>> setTrustLevel(@PathVariable Long id,
                                                @RequestBody TrustLevelRequest req) {
        queryService.setTrustLevel(id, req.getTrustLevel());
        AgentRegistry a = queryService.getById(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentKey", a.getAgentKey());
        data.put("trustLevel", a.getTrustLevel());
        data.put("trustLevelLabel", com.aihub.agent.runtime.TrustLevel.of(a.getTrustLevel()).label());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_AGENT, a.getAgentKey(),
                "信任级别改为 " + a.getTrustLevel() + "（决定哪些动作还需人工审批）");
        return R.ok(data, "已保存");
    }

    @Data
    public static class TrustLevelRequest {
        /** STRICT / STANDARD / TRUSTED；空或拼错按 STANDARD */
        private String trustLevel;
    }

    /** 转成前端视图：补上状态中文名与"为什么不可用"的说明，避免前端硬编码状态字典。 */
    private Map<String, Object> toView(AgentRegistry a) {
        boolean disabled = Boolean.FALSE.equals(a.getEnabled());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("agentKey", a.getAgentKey());
        m.put("displayName", a.getDisplayName());
        m.put("agentType", a.getAgentType());
        m.put("executablePath", a.getExecutablePath());
        m.put("version", a.getVersion());
        // model 是上次探测到的实际模型，modelOverride 是用户指定的，effectiveModel 是下次执行真正会用的。
        // 三个都给出，页面才能解释"我改成 A 了为什么显示的却是 B"。
        m.put("model", a.getModel());
        m.put("modelOverride", a.getModelOverride());
        m.put("effectiveModel", queryService.effectiveModel(a));
        m.put("protocol", a.getProtocol());
        m.put("acpCommand", a.getAcpCommand());
        m.put("acpAdapterPath", a.getAcpAdapterPath());
        m.put("status", a.getStatus());
        m.put("statusLabel", disabled ? "已停用" : statusLabel(a.getStatus()));
        // 停用的 Agent 一律不可调度，哪怕它的探测状态还是 ONLINE。
        m.put("dispatchable", !disabled && AgentStatus.dispatchable(a.getStatus()));
        m.put("authStatus", a.getAuthStatus());
        m.put("authMethod", a.getAuthMethod());
        m.put("maxConcurrency", a.getMaxConcurrency());
        m.put("currentSessions", a.getCurrentSessions());
        m.put("successCount", a.getSuccessCount());
        m.put("failCount", a.getFailCount());
        m.put("successRate", successRate(a));
        m.put("workDir", a.getWorkDir());
        m.put("lastHeartbeatAt", a.getLastHeartbeatAt());
        m.put("lastCheckedAt", a.getLastCheckedAt());
        m.put("lastError", a.getLastError());
        m.put("enabled", a.getEnabled());
        // 信任级别：决定这个 Agent 的哪些动作还需要人点一下。
        // 同时给出中文名，前端就不必再维护一份档位字典（并因此和这里走岔）。
        m.put("trustLevel", com.aihub.agent.runtime.TrustLevel.of(a.getTrustLevel()).name());
        m.put("trustLevelLabel",
                com.aihub.agent.runtime.TrustLevel.of(a.getTrustLevel()).label());
        return m;
    }

    private Integer successRate(AgentRegistry a) {
        int s = a.getSuccessCount() == null ? 0 : a.getSuccessCount();
        int f = a.getFailCount() == null ? 0 : a.getFailCount();
        if (s + f == 0) {
            return null;
        }
        return Math.round(s * 100f / (s + f));
    }

    private String statusLabel(String status) {
        return switch (status) {
            case AgentStatus.NOT_INSTALLED -> "未安装";
            case AgentStatus.INSTALLED -> "已安装";
            case AgentStatus.UNAUTHENTICATED -> "未认证";
            case AgentStatus.CONNECTABLE -> "可连接";
            case AgentStatus.ONLINE -> "在线";
            case AgentStatus.BUSY -> "忙碌";
            case AgentStatus.OFFLINE -> "离线";
            case AgentStatus.ERROR -> "异常";
            case AgentStatus.UNSUPPORTED -> "不支持当前任务";
            default -> status;
        };
    }

    @Data
    public static class WeightRequest {
        @Min(value = 0, message = "权重不能小于 0")
        @Max(value = 100, message = "权重不能大于 100")
        private Integer weight;
    }

    @Data
    public static class EnabledRequest {
        private Boolean enabled;
    }

    @Data
    public static class ModelRequest {
        /** 真实 API 模型 ID；null 或空串表示恢复跟随全局默认 */
        private String model;
    }
}
