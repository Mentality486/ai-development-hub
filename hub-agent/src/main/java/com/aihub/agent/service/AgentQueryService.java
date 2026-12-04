package com.aihub.agent.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.agent.mapper.ModelOptionMapper;
import com.aihub.agent.runtime.AgentModelRelay;
import com.aihub.agent.runtime.AgentProcessPool;
import com.aihub.agent.runtime.TrustLevel;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 查询与能力维护。读操作走这里，发现/握手等重操作在 AgentDiscoveryService。 */
@Service
public class AgentQueryService {

    private static final Logger log = LoggerFactory.getLogger(AgentQueryService.class);

    private final AgentRegistryMapper registryMapper;
    private final AgentCapabilityMapper capabilityMapper;
    private final AgentStatusHistoryMapper historyMapper;
    private final AgentProcessPool processPool;
    private final AgentModelRelay modelRelay;
    private final ModelOptionMapper modelOptionMapper;

    public AgentQueryService(AgentRegistryMapper registryMapper,
                             AgentCapabilityMapper capabilityMapper,
                             AgentStatusHistoryMapper historyMapper,
                             AgentProcessPool processPool,
                             AgentModelRelay modelRelay,
                             ModelOptionMapper modelOptionMapper) {
        this.registryMapper = registryMapper;
        this.capabilityMapper = capabilityMapper;
        this.historyMapper = historyMapper;
        this.processPool = processPool;
        this.modelRelay = modelRelay;
        this.modelOptionMapper = modelOptionMapper;
    }

    /**
     * 管理页面用的全量列表：<b>包含已停用的 Agent</b>。
     *
     * <p>这里曾经调 {@code selectEnabled()}，后果是"停用"等于从界面上彻底消失，
     * 用户再也找不到"启用"按钮把人拉回来——这就是"停用下线了不能重新连接上线"的根因。
     * 调度侧（TaskService）仍然只取 enabled 的，两处用途不同，不能共用同一个查询。
     */
    public List<AgentRegistry> list() {
        return registryMapper.selectAll();
    }

    public AgentRegistry getById(Long id) {
        AgentRegistry a = registryMapper.selectById(id);
        if (a == null) {
            throw new BusinessException(ErrorCode.AGENT_NOT_FOUND);
        }
        return a;
    }

    public List<AgentCapability> capabilities(Long agentId) {
        return capabilityMapper.selectByAgentId(agentId);
    }

    public List<AgentStatusHistory> history(Long agentId, int limit) {
        return historyMapper.selectRecent(agentId, limit);
    }

    /** 列表页需要的汇总：各状态计数，避免前端自己数。 */
    public Map<String, Object> summary() {
        List<AgentRegistry> all = list();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of(AgentStatus.NOT_INSTALLED, AgentStatus.INSTALLED, AgentStatus.UNAUTHENTICATED,
                AgentStatus.CONNECTABLE, AgentStatus.ONLINE, AgentStatus.BUSY, AgentStatus.OFFLINE,
                AgentStatus.ERROR, AgentStatus.UNSUPPORTED)) {
            byStatus.put(s, 0);
        }
        int dispatchable = 0;
        int disabled = 0;
        int totalSessions = 0;
        int maxSessions = 0;
        for (AgentRegistry a : all) {
            byStatus.merge(a.getStatus(), 1, Integer::sum);
            // 停用的 Agent 无论探测成什么样都不能被调度，否则"停用"就只是个装饰。
            if (Boolean.FALSE.equals(a.getEnabled())) {
                disabled++;
            } else if (AgentStatus.dispatchable(a.getStatus())) {
                dispatchable++;
            }
            totalSessions += a.getCurrentSessions() == null ? 0 : a.getCurrentSessions();
            maxSessions += a.getMaxConcurrency() == null ? 0 : a.getMaxConcurrency();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", all.size());
        m.put("dispatchable", dispatchable);
        m.put("disabled", disabled);
        m.put("byStatus", byStatus);
        m.put("currentSessions", totalSessions);
        m.put("maxSessions", maxSessions);
        return m;
    }

    /** 更新单个能力权重。0-100，越界直接拒绝。 */
    public void updateCapabilityWeight(Long agentId, Long capabilityId, Integer weight) {
        if (weight == null || weight < 0 || weight > 100) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "权重必须在 0-100 之间");
        }
        AgentCapability c = capabilityMapper.selectById(capabilityId);
        if (c == null || !c.getAgentId().equals(agentId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "能力项不存在");
        }
        c.setWeight(weight);
        capabilityMapper.updateById(c);
    }

    /**
     * 启用/停用 Agent。
     *
     * <p>停用要同时做三件事，少一件都会出现"界面说停用了、实际还在跑"的矛盾：
     * <ol>
     *   <li>置 enabled=false —— 调度侧（TaskService）据此排除它</li>
     *   <li><b>关掉已缓存的 ACP 子进程</b> —— 否则长驻进程继续占用资源，且状态仍是 ONLINE</li>
     *   <li>把状态改成 OFFLINE 并记一条状态历史 —— 让页面和审计都知道这是人为下线，不是探测失败</li>
     * </ol>
     *
     * <p>启用时不直接置 ONLINE：那要多跑一次探测才知道真假。这里只恢复 enabled，
     * 状态留给健康检查去确认——"启用"和"确认能干活"是两件事，不能混。
     */
    public void setEnabled(Long id, boolean enabled) {
        AgentRegistry a = getById(id);
        boolean wasEnabled = Boolean.TRUE.equals(a.getEnabled());
        a.setEnabled(enabled);
        registryMapper.updateById(a);

        if (!enabled) {
            // 停用：进程必须真的收掉，否则等于没停。
            processPool.evict(a.getAgentKey());
            String from = a.getStatus();
            registryMapper.updateStatusAndError(id, AgentStatus.OFFLINE, "已被人为停用，不参与调度");
            recordHistory(id, from, AgentStatus.OFFLINE, "人为停用");
        } else if (!wasEnabled) {
            // 启用：不假设它可用，只把状态拉到"离线"，等健康检查给结论。
            registryMapper.updateStatusAndError(id, AgentStatus.OFFLINE, "已启用，尚未检查，请点一次健康检查");
            recordHistory(id, a.getStatus(), AgentStatus.OFFLINE, "人为启用，等待健康检查");
        }
    }

    /**
     * 给单个 Agent 换模型。
     *
     * @param modelId 真实 API 模型 ID；传 null 或空表示恢复"跟随全局默认"
     *                <p>换了模型必须重建 ACP 子进程：模型是在拉起进程时通过环境变量/配置文件
     *                注入的，缓存里的老进程还跑着老模型。不 evict 的话页面显示新模型、实际跑旧模型，
     *                这种"看起来生效了"的假象最难排查。
     */
    public void setModel(Long id, String modelId) {
        AgentRegistry a = getById(id);
        String normalized = modelId == null || modelId.isBlank() ? null : modelId.trim();

        if (normalized != null && !modelOptionMapper.selectEnabledIds().contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不支持的模型：" + normalized + "，可选 " + modelOptionMapper.selectEnabledIds());
        }

        registryMapper.updateModelOverride(id, normalized);
        // 进程已按旧模型启动，必须丢弃重建，否则改动不生效。
        processPool.evict(a.getAgentKey());

        String effective = modelRelay.resolveModel(normalized);
        registryMapper.updateModel(id, effective);
        log.info("Agent [{}] 模型已切换为 {}（override={}），已重建进程", a.getAgentKey(), effective, normalized);
    }

    /** 可选的模型清单，来自 hub_model_option，避免前端硬编码。 */
    public List<Map<String, Object>> modelOptions() {
        return modelOptionMapper.selectEnabled();
    }

    /**
     * 改这个 Agent 的信任级别。
     *
     * <p>与换模型不同，改它**不需要**重建进程：信任级别不注入子进程，
     * 它在审批闸门查库的那一刻才被读取。所以这里只用显式 SQL 更新一列 ——
     * 顺带避开 {@code updateById} 跳过 null 的老问题。
     *
     * <p>之所以要留痕：把 STANDARD 调成 TRUSTED 等于以后不再为本地容器起停、
     * 删除、装依赖点确认，这是一个"降低监管"的动作，出问题时得能查到是谁、什么时候调的。
     */
    public void setTrustLevel(Long id, String raw) {
        AgentRegistry a = getById(id);
        TrustLevel level = TrustLevel.of(raw);
        registryMapper.updateTrustLevel(id, level.name());
        log.info("Agent [{}] 信任级别改为 {}（撤销/降低监管类改动）", a.getAgentKey(), level.name());
    }

    /** 某个 Agent 当前实际生效的模型（override 优先，否则全局默认）。 */
    public String effectiveModel(AgentRegistry a) {
        return modelRelay.resolveModel(a.getModelOverride());
    }

    /** 全局默认模型，前端下拉框要显示"跟随时用的是什么"。 */
    public String defaultModel() {
        return modelRelay.defaultModel();
    }

    private void recordHistory(Long agentId, String from, String to, String reason) {
        AgentStatusHistory h = new AgentStatusHistory();
        h.setAgentId(agentId);
        h.setFromStatus(from);
        h.setToStatus(to);
        h.setReason(reason);
        h.setDetail(reason);
        historyMapper.insert(h);
    }

    /** 所有能力项按能力码聚合，供"能力矩阵"表格直接渲染。 */
    public List<Map<String, Object>> capabilityMatrix() {
        List<AgentRegistry> agents = list();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();
        for (AgentRegistry a : agents) {
            for (AgentCapability c : capabilityMapper.selectByAgentId(a.getId())) {
                Map<String, Object> row = byCode.computeIfAbsent(c.getCapabilityCode(), code -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("capabilityCode", code);
                    m.put("capabilityName", c.getCapabilityName());
                    m.put("agents", new LinkedHashMap<String, Integer>());
                    return m;
                });
                @SuppressWarnings("unchecked")
                Map<String, Integer> m = (Map<String, Integer>) row.get("agents");
                m.put(a.getAgentKey(), c.getWeight());
            }
        }
        rows.addAll(byCode.values());
        return rows;
    }
}
