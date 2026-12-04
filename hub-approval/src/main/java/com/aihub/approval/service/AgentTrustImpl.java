package com.aihub.approval.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentTrust;
import com.aihub.agent.runtime.TrustLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 从 {@code agent_registry} 读信任级别。
 *
 * <p>放在 {@code hub-approval} 而不是 {@code hub-agent}：读它的动机是"决定要不要审批"，
 * 而 {@code hub-agent} 里没有任何地方需要问这个问题。放错模块会让 hub-agent 平白多一个
 * 只有审批才用的接口。
 *
 * <p><b>查库失败时按 STANDARD 处理</b>，不按 TRUSTED：库挂了的时候恰恰是最不该放松的时候。
 * 这条和 {@code TeamLeadReader} 里"取不到就当不是团队长"是同一个取向 ——
 * 缺信息时选更保守的那个分支，且不报错掩盖过去。
 */
@Component
public class AgentTrustImpl implements AgentTrust {

    private static final Logger log = LoggerFactory.getLogger(AgentTrustImpl.class);

    private final AgentRegistryMapper agentRegistryMapper;

    public AgentTrustImpl(AgentRegistryMapper agentRegistryMapper) {
        this.agentRegistryMapper = agentRegistryMapper;
    }

    @Override
    public TrustLevel of(String agentKey) {
        if (agentKey == null || agentKey.isBlank()) {
            return TrustLevel.STANDARD;
        }
        try {
            AgentRegistry a = agentRegistryMapper.selectByKey(agentKey.trim());
            if (a == null) {
                // 未登记的 Agent 按标准级别：能跑到这一行说明它确实在执行，
                // 但没有记录来支撑"它值得少问一句"。
                log.debug("Agent {} 未在 agent_registry 里登记，按标准级别处理", agentKey);
                return TrustLevel.STANDARD;
            }
            return TrustLevel.of(a.getTrustLevel());
        } catch (RuntimeException e) {
            log.warn("读 Agent {} 的信任级别失败，按标准级别处理：{}", agentKey, e.getMessage());
            return TrustLevel.STANDARD;
        }
    }
}
