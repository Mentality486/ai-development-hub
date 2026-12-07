package com.aihub.agent.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentSessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Agent 占用的唯一事实来源：把"现在有几个活在跑"投影回注册表。
 *
 * <p><b>为什么要有这个类</b>：{@code agent_registry} 上那两个运行态字段
 * （{@code current_sessions}、{@code status=BUSY}）在全仓曾经<b>没有任何写入方</b>。
 * 它们被建表、被仪表盘展示、被调度打分读取，就是没人写。后果是一整片数字失真：
 * 忙碌数恒 0、可用数恒等于总数、"负载 0/1"永远不动，而一个已经满载的 Agent
 * 在页面上仍然显示"空闲"，调度器照样把活派过去，然后在建会话那一步撞墙。
 *
 * <p>真正的占用事实在 {@code agent_session.status='BUSY'} 的行数里。本类只做投影，
 * 不另存一份自己的计数 —— 两份计数一定会漂移，而漂移之后没人知道该信哪一份。
 *
 * <p><b>为什么单独成类而不是各写一份</b>：占用会在两个时机变化 ——
 * 执行开始/结束时（{@code AgentExecutionService}，要及时）和定时巡检时
 * （{@code AgentHealthMonitor}，做兜底）。两处必须用同一套判定，
 * 否则"及时"这条路认为满载、"兜底"那条认为不满载，就会来回抖。
 */
@Service
public class AgentOccupancy {

    private static final Logger log = LoggerFactory.getLogger(AgentOccupancy.class);

    private final AgentRegistryMapper registryMapper;
    private final AgentSessionMapper sessionMapper;

    public AgentOccupancy(AgentRegistryMapper registryMapper, AgentSessionMapper sessionMapper) {
        this.registryMapper = registryMapper;
        this.sessionMapper = sessionMapper;
    }

    /**
     * 重算并写回某个 Agent 的占用。
     *
     * <p>不传增量而是重算：多个会话可能同时开或关，增量加减在并发下必然算错，
     * 而 {@code COUNT(*)} 永远是对的，代价只是一条走索引的 SQL。
     *
     * @return 当前的忙碌会话数；查不出来时返回 {@code -1}（调用方据此跳过状态判定）
     */
    public int sync(Long agentId) {
        if (agentId == null) {
            return -1;
        }
        try {
            int busy = sessionMapper.countBusyByAgent(agentId);
            registryMapper.updateCurrentSessions(agentId, busy);
            AgentRegistry agent = registryMapper.selectById(agentId);
            if (agent != null) {
                flip(agent, busy);
            }
            return busy;
        } catch (RuntimeException e) {
            // 状态展示是次要的，跑任务才是主要的 —— 这里绝不外抛。
            // 外抛会让"执行收尾"这种必经路径因为一条统计 SQL 而失败。
            log.debug("同步 Agent {} 占用失败：{}", agentId, e.getMessage());
            return -1;
        }
    }

    /**
     * 按"是否满载"翻 ONLINE ↔ BUSY。
     *
     * <p><b>只在 ONLINE/BUSY 之间翻</b>：{@code ERROR}、{@code UNAUTHENTICATED}、
     * {@code NOT_INSTALLED} 这些是探测结论，不该被一次并发变化抹掉。定时任务
     * 凭一个并发数就把 ERROR 改成 BUSY，会让真正的问题消失得更彻底。
     *
     * <p><b>判满载用 {@code busy >= max} 而不是 {@code busy > 0}</b>：{@link AgentStatus}
     * 里 BUSY 的定义是"已达最大并发"，不是"有活在跑"。用 {@code busy > 0} 会把
     * 只有两格容量、跑了 1 个的 Agent 也标成满载 —— 调度器不敢再用剩下那一格，
     * 等于把并发上限白白砍成 1。这个错法很隐蔽：页面上看起来"忙碌"是对的，
     * 只有并发上限 &gt; 1 的 Agent 才暴露出来。
     */
    private void flip(AgentRegistry agent, int busy) {
        int max = safeMax(agent.getMaxConcurrency());
        String status = agent.getStatus();
        if (busy >= max && AgentStatus.ONLINE.equals(status)) {
            registryMapper.transitionStatus(agent.getId(), AgentStatus.ONLINE, AgentStatus.BUSY);
        } else if (busy < max && AgentStatus.BUSY.equals(status)) {
            registryMapper.transitionStatus(agent.getId(), AgentStatus.BUSY, AgentStatus.ONLINE);
        }
    }

    /** 并发上限为空的语义与执行侧保持一致：按 1 处理，不能按 0（那等于一个都不许跑）。 */
    public static int safeMax(Integer v) {
        return v == null || v <= 0 ? 1 : v;
    }
}
