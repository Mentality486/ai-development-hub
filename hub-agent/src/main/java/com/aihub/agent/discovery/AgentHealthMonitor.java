package com.aihub.agent.discovery;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.agent.service.AgentOccupancy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Agent 状态巡检：把"在线"从一次性快照变成持续事实。
 *
 * <p><b>修的是什么</b>：原来 Agent 的状态只在<b>启动时</b>探测一次
 * （{@code AgentDiscoveryRunner} 是个 {@code ApplicationRunner}），之后永不复查。
 * 一个跑了三天的中枢，页面上那三个「在线」是三天前那一刻的结论：期间 Agent 可能
 * 被升级、PATH 变了、登录过期、二进制被删，页面照旧显示在线，调度器也照旧把活
 * 派过去 —— 然后任务在 {@code createSession} 那一步莫名其妙失败。
 *
 * <p><b>为什么不干脆定个时反复调 {@code probe}</b>：{@code AgentProbe} 会真实拉起
 * ACP 子进程、建会话、还发一条 prompt 等 90 秒。三个 Agent 轮一遍是分钟级开销，
 * 每几分钟做一次既浪费又容易和正在跑的任务抢资源。所以这里分两层：
 * <ul>
 *   <li><b>轻层（每轮都做）</b>：可执行文件还在不在、当前并发占用是多少、
 *       状态该不该在 ONLINE/BUSY 之间翻。代价接近零。</li>
 *   <li><b>重层（按间隔做）</b>：真正重探一次。间隔默认 30 分钟，可配。</li>
 * </ul>
 *
 * <p><b>并发占用不在这里判</b>：判定规则在 {@link AgentOccupancy}，
 * 执行侧的起止时刻也在用它。两处若各写一份，一个认为满载、一个认为不满载，
 * 状态就会来回抖。
 */
@Component
public class AgentHealthMonitor {

    private static final Logger log = LoggerFactory.getLogger(AgentHealthMonitor.class);

    private final AgentRegistryMapper registryMapper;
    private final AgentStatusHistoryMapper historyMapper;
    private final AgentOccupancy occupancy;

    /**
     * 重探间隔（分钟）。0 或负数 = 只做轻层检查，永不重探。
     *
     * <p>做成可配而不是写死：有人把 Agent 装在网络盘上，重探要几十秒；
     * 也有人要求"绝对不能被探测打扰"，那就关掉。
     */
    @Value("${hub.agent.reprobe-minutes:30}")
    private int reprobeMinutes;

    /**
     * 用 {@code ObjectProvider} 拿 {@link AgentDiscoveryService} 而不是构造器依赖。
     *
     * <p>理由和本项目其它地方一致：监测器是"锦上添花"的组件，缺了它系统照样能跑，
     * 不该因为它而让整个 hub-agent 起不来；单测里也可以完全不给它。
     */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<AgentDiscoveryService> discoveryProvider;

    public AgentHealthMonitor(AgentRegistryMapper registryMapper,
                              AgentStatusHistoryMapper historyMapper,
                              AgentOccupancy occupancy) {
        this.registryMapper = registryMapper;
        this.historyMapper = historyMapper;
        this.occupancy = occupancy;
    }

    /**
     * 巡检入口。
     *
     * <p>{@code fixedDelay} 而不是 {@code fixedRate}：上一轮没跑完就不该叠下一轮，
     * 否则重探一慢就会堆栈式并发探测同一批 Agent。
     *
     * <p>初值 60 秒：启动时 {@code AgentDiscoveryRunner} 正在跑首次全量探测，
     * 太早进来会和它抢同一条 ACP 连接。
     */
    @Scheduled(fixedDelayString = "${hub.agent.health-interval-ms:120000}", initialDelay = 60_000)
    public void tick() {
        List<AgentRegistry> all;
        try {
            all = registryMapper.selectEnabled();
        } catch (RuntimeException e) {
            // 数据库抖动不该让定时任务死掉 —— 抛出去的话这个 @Scheduled 方法
            // 会被 Spring 永久停用（本项目在审批过期任务上踩过这个坑）。
            log.warn("Agent 巡检读注册表失败（下轮重试）：{}", e.getMessage());
            return;
        }
        if (all.isEmpty()) {
            return;
        }
        boolean deep = reprobeMinutes > 0;
        for (AgentRegistry agent : all) {
            try {
                refreshOne(agent, deep);
            } catch (RuntimeException e) {
                log.warn("Agent {} 巡检出错（继续下一个）：{}", agent.getAgentKey(), e.getMessage());
            }
        }
    }

    /** 单个 Agent 的一轮巡检。包内可见，便于单测直接调。 */
    void refreshOne(AgentRegistry agent, boolean allowReprobe) {
        if (agent == null || agent.getId() == null) {
            return;
        }
        String key = agent.getAgentKey();

        // ── 占用投影：无论状态如何都要写，它就是"现在有几个活在跑"
        int busy = occupancy.sync(agent.getId());

        // ── 轻层：可执行文件没了就是"肯定不能干活"，不必等重探
        if (!executablePresent(agent)) {
            degrade(agent, AgentStatus.NOT_INSTALLED, "可执行文件不存在：" + agent.getExecutablePath());
            return;
        }

        // ── 重层：真的重探一次
        //
        // 三个条件都要自己判，不能只信调用方传进来的 allowReprobe：
        // 这里是包内可见的入口，测试和将来别的调度都可能直接调它，
        // 把"重探开关是不是关着"交给调用方去记，迟早有一条路忘了问。
        // 实测就是这么漏的：配置关掉重探后，直连调用仍去拉了子进程。
        if (!allowReprobe || reprobeMinutes <= 0 || !shouldReprobe(agent)) {
            return;
        }
        AgentDiscoveryService discovery = discoveryProvider == null
                ? null : discoveryProvider.getIfAvailable();
        if (discovery == null) {
            return;
        }
        // 有活在跑的时候不重探：AgentProbe 会拉起子进程并真发一条 prompt，
        // 和正在执行的任务抢同一个 ACP 连接，还可能把 run 的输出搅乱。
        if (busy > 0) {
            return;
        }
        discovery.discoverOne(agent);
    }

    /**
     * 距上次检查够不够久了。
     *
     * <p>用 {@code last_checked_at} 而不是内存时间戳：重启后接着算，
     * 不会每次启动都把三个 Agent 重探一遍（那正好是最不该加负载的时刻）。
     */
    private boolean shouldReprobe(AgentRegistry agent) {
        LocalDateTime last = agent.getLastCheckedAt();
        if (last == null) {
            return true;
        }
        return last.plusMinutes(Math.max(1, reprobeMinutes)).isBefore(LocalDateTime.now());
    }

    /**
     * 可执行文件是否还在。
     *
     * <p>路径为空时<b>不判为丢失</b>：靠 relay/内置模型的 Agent 可能没有独立可执行文件，
     * 那是探测层该给结论的事，不是这里凭一个空值就能下判断的。
     */
    private static boolean executablePresent(AgentRegistry agent) {
        String path = agent.getExecutablePath();
        if (path == null || path.isBlank()) {
            return true;
        }
        try {
            return java.nio.file.Files.isExecutable(java.nio.file.Path.of(path));
        } catch (RuntimeException e) {
            // 路径非法（含 NUL、格式错）也算不可执行
            return false;
        }
    }

    /**
     * 状态降级并留痕。
     *
     * <p>只在状态真的变化时写历史：这个方法是两分钟跑一次的，
     * 无条件写历史会让 {@code agent_status_history} 变成噪声表，
     * 真出事时反而翻不到。
     */
    private void degrade(AgentRegistry agent, String to, String reason) {
        if (to.equals(agent.getStatus())) {
            // 状态已经是它了，但 last_error 可能是新的（比如路径变了），仍要更新
            registryMapper.updateLastError(agent.getId(), truncate(reason));
            return;
        }
        transition(agent, to, truncate(reason));
    }

    private void transition(AgentRegistry agent, String to, String reason) {
        String from = agent.getStatus();
        int n = registryMapper.transitionStatus(agent.getId(), from, to);
        if (n == 0) {
            // 条件 UPDATE 没命中：说明这一行刚被别的线程改过（探测线程/调度线程）。
            // 不要重试覆盖 —— 对方的结论更新，谁最后写谁负责。
            log.debug("Agent {} 状态迁移 {} → {} 未生效（并发修改），本轮放弃",
                    agent.getAgentKey(), from, to);
            return;
        }
        agent.setStatus(to);
        if (reason != null) {
            registryMapper.updateLastError(agent.getId(), reason);
        }
        recordHistory(agent.getId(), from, to, reason);
        log.info("Agent {} 状态变更: {} → {} ({})", agent.getAgentKey(),
                AgentStatus.label(from), AgentStatus.label(to),
                reason == null ? "可执行文件缺失" : reason);
    }

    private void recordHistory(Long agentId, String from, String to, String reason) {
        try {
            AgentStatusHistory h = new AgentStatusHistory();
            h.setAgentId(agentId);
            h.setFromStatus(from);
            h.setToStatus(to);
            h.setReason(reason == null ? "巡检" : reason);
            h.setDetail("由 AgentHealthMonitor 定时巡检写入");
            historyMapper.insert(h);
        } catch (RuntimeException e) {
            log.debug("写 Agent {} 状态历史失败：{}", agentId, e.getMessage());
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 480 ? s.substring(0, 480) : s;
    }
}
