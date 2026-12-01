package com.aihub.web.agent;

import com.aihub.agent.discovery.AgentDiscoveryService;
import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.service.AgentQueryService;
import com.aihub.common.R;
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

    public AgentController(AgentQueryService queryService, AgentDiscoveryService discoveryService) {
        this.queryService = queryService;
        this.discoveryService = discoveryService;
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
        return R.ok(null, "已保存");
    }

    @PostMapping("/{id}/enabled")
    public R<Void> setEnabled(@PathVariable Long id, @RequestBody EnabledRequest req) {
        queryService.setEnabled(id, Boolean.TRUE.equals(req.getEnabled()));
        return R.ok(null, "已更新");
    }

    /** 转成前端视图：补上状态中文名与"为什么不可用"的说明，避免前端硬编码状态字典。 */
    private Map<String, Object> toView(AgentRegistry a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("agentKey", a.getAgentKey());
        m.put("displayName", a.getDisplayName());
        m.put("agentType", a.getAgentType());
        m.put("executablePath", a.getExecutablePath());
        m.put("version", a.getVersion());
        m.put("model", a.getModel());
        m.put("protocol", a.getProtocol());
        m.put("acpCommand", a.getAcpCommand());
        m.put("acpAdapterPath", a.getAcpAdapterPath());
        m.put("status", a.getStatus());
        m.put("statusLabel", statusLabel(a.getStatus()));
        m.put("dispatchable", AgentStatus.dispatchable(a.getStatus()));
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
}
