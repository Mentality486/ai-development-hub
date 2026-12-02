package com.aihub.agent.discovery;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Agent 发现与状态维护。
 *
 * <p>发现分两步：先扫描注册表中已知 Agent（startup 自动执行一次），再把探测结果写回
 * agent_registry 并在状态变化时追加 agent_status_history。所有状态变更都留原因，
 * 这样页面上回答"它为什么不可用"时不需要人回忆。
 *
 * <p>注意：探测包含真实拉起 ACP 子进程，属于重操作，因此单个 Agent 失败不影响其它 Agent。
 */
@Service
public class AgentDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(AgentDiscoveryService.class);

    private final AgentRegistryMapper registryMapper;
    private final AgentStatusHistoryMapper historyMapper;
    private final AgentProbe probe;

    public AgentDiscoveryService(AgentRegistryMapper registryMapper,
                                 AgentStatusHistoryMapper historyMapper,
                                 AgentProbe probe) {
        this.registryMapper = registryMapper;
        this.historyMapper = historyMapper;
        this.probe = probe;
    }

    /** 发现所有启用的 Agent，返回逐个结果。 */
    public List<DiscoveryOutcome> discoverAll() {
        List<AgentRegistry> all = registryMapper.selectEnabled();
        List<DiscoveryOutcome> results = new ArrayList<>();
        for (AgentRegistry agent : all) {
            try {
                results.add(discoverOne(agent));
            } catch (Exception e) {
                log.error("发现 Agent 失败: {}", agent.getAgentKey(), e);
                results.add(new DiscoveryOutcome(agent.getAgentKey(), AgentStatus.ERROR, e.getMessage(), List.of()));
            }
        }
        return results;
    }

    public DiscoveryOutcome discoverOne(AgentRegistry agent) {
        AgentProbe.ProbeResult r = probe.probe(agent);
        apply(agent, r);
        return new DiscoveryOutcome(agent.getAgentKey(), r.status(), r.error(), r.checks());
    }

    /** 把探测结果落库，并在状态变化时写历史。 */
    private void apply(AgentRegistry agent, AgentProbe.ProbeResult r) {
        String from = agent.getStatus();
        agent.setStatus(r.status());
        agent.setVersion(r.version());
        agent.setAuthStatus(r.authStatus());
        agent.setAuthMethod(r.authMethod());
        // 模型每次都覆盖：探测不到就如实置空，避免上一轮的旧值（曾经错存成认证提示语）残留。
        // 注意：MyBatis-Plus 的 updateById 默认忽略 null 字段，所以置空必须显式 set，
        // 否则 DELETE 不掉的旧值会一直挂在页面上（实测 codex 一直显示 "Login with ChatGPT"）。
        agent.setModel(r.model());
        agent.setLastError(r.error());
        agent.setLastCheckedAt(LocalDateTime.now());
        if (AgentStatus.ONLINE.equals(r.status()) || AgentStatus.CONNECTABLE.equals(r.status())) {
            agent.setLastHeartbeatAt(LocalDateTime.now());
        }
        registryMapper.updateById(agent);
        registryMapper.updateModel(agent.getId(), r.model());
        // last_error 也必须显式写：updateById 会跳过 null，
        // 否则"上次失败过"的错误信息会一直挂在页面上，看起来还在报错其实早好了。
        registryMapper.updateLastError(agent.getId(), r.error());

        if (!java.util.Objects.equals(from, r.status())) {
            AgentStatusHistory h = new AgentStatusHistory();
            h.setAgentId(agent.getId());
            h.setFromStatus(from);
            h.setToStatus(r.status());
            h.setReason(shortReason(r));
            h.setDetail(String.join("\n", r.checks()));
            historyMapper.insert(h);
            log.info("Agent {} 状态变更: {} → {} ({})", agent.getAgentKey(), from, r.status(), shortReason(r));
        }
    }

    private String shortReason(AgentProbe.ProbeResult r) {
        if (r.error() != null) {
            return r.error().length() > 480 ? r.error().substring(0, 480) : r.error();
        }
        return switch (r.status()) {
            case AgentStatus.ONLINE, AgentStatus.CONNECTABLE -> "探测通过，ACP 会话可用";
            case AgentStatus.UNAUTHENTICATED -> "ACP 可用但未认证";
            case AgentStatus.INSTALLED -> "已安装，但无法建立 ACP 会话";
            default -> r.status();
        };
    }

    /** 单次发现的结果。checks 是给人看的取证链，前端直接展示。 */
    public record DiscoveryOutcome(String agentKey, String status, String error, List<String> checks) {
    }
}
