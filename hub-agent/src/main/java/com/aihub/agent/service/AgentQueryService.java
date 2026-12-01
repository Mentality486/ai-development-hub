package com.aihub.agent.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 查询与能力维护。读操作走这里，发现/握手等重操作在 AgentDiscoveryService。 */
@Service
public class AgentQueryService {

    private final AgentRegistryMapper registryMapper;
    private final AgentCapabilityMapper capabilityMapper;
    private final AgentStatusHistoryMapper historyMapper;

    public AgentQueryService(AgentRegistryMapper registryMapper,
                             AgentCapabilityMapper capabilityMapper,
                             AgentStatusHistoryMapper historyMapper) {
        this.registryMapper = registryMapper;
        this.capabilityMapper = capabilityMapper;
        this.historyMapper = historyMapper;
    }

    public List<AgentRegistry> list() {
        return registryMapper.selectEnabled();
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
        int totalSessions = 0;
        int maxSessions = 0;
        for (AgentRegistry a : all) {
            byStatus.merge(a.getStatus(), 1, Integer::sum);
            if (AgentStatus.dispatchable(a.getStatus())) {
                dispatchable++;
            }
            totalSessions += a.getCurrentSessions() == null ? 0 : a.getCurrentSessions();
            maxSessions += a.getMaxConcurrency() == null ? 0 : a.getMaxConcurrency();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", all.size());
        m.put("dispatchable", dispatchable);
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

    /** 启用/停用 Agent。停用后不参与发现与调度。 */
    public void setEnabled(Long id, boolean enabled) {
        AgentRegistry a = getById(id);
        a.setEnabled(enabled);
        registryMapper.updateById(a);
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
