package com.aihub.agent.discovery;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.agent.service.AgentOccupancy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 巡检器的行为守卫。
 *
 * <p>这里钉的三件事都是"做错了不会报错、只会悄悄不干活"的类型：
 * <ol>
 *   <li>可执行文件没了要降级（否则页面永远显示在线，任务在拉起子进程时莫名其妙失败）；</li>
 *   <li>有活在跑的时候不能重探（探测会真发一条 prompt，和正在执行的任务抢同一个 ACP 连接）；</li>
 *   <li>条件 UPDATE 没命中时要放弃而不是覆盖（并发写会互相抹掉对方的结论）。</li>
 * </ol>
 */
class AgentHealthMonitorTest {

    private final AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
    private final AgentStatusHistoryMapper historyMapper = mock(AgentStatusHistoryMapper.class);
    private final AgentOccupancy occupancy = mock(AgentOccupancy.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<AgentDiscoveryService> discoveryProvider = mock(ObjectProvider.class);
    private final AgentDiscoveryService discovery = mock(AgentDiscoveryService.class);

    private AgentHealthMonitor monitor;

    @BeforeEach
    void setUp() {
        monitor = new AgentHealthMonitor(registryMapper, historyMapper, occupancy);
        ReflectionTestUtils.setField(monitor, "reprobeMinutes", 30);
        ReflectionTestUtils.setField(monitor, "discoveryProvider", discoveryProvider);
        when(discoveryProvider.getIfAvailable()).thenReturn(discovery);
    }

    private AgentRegistry agent(String status, String exePath, LocalDateTime checkedAt) {
        AgentRegistry a = new AgentRegistry();
        a.setId(1L);
        a.setAgentKey("claude-code");
        a.setStatus(status);
        a.setExecutablePath(exePath);
        a.setMaxConcurrency(1);
        a.setLastCheckedAt(checkedAt);
        return a;
    }

    @Test
    @DisplayName("可执行文件没了就降级成未安装，并记下路径")
    void missingExecutableDegrades() {
        when(occupancy.sync(1L)).thenReturn(0);
        when(registryMapper.transitionStatus(1L, AgentStatus.ONLINE, AgentStatus.NOT_INSTALLED)).thenReturn(1);

        monitor.refreshOne(agent(AgentStatus.ONLINE, "/nonexistent/claude-code", LocalDateTime.now()), true);

        verify(registryMapper).transitionStatus(1L, AgentStatus.ONLINE, AgentStatus.NOT_INSTALLED);
        verify(registryMapper).updateLastError(eq(1L), anyString());
        // 文件都不在了，不该再去拉起子进程重探
        verify(discovery, never()).discoverOne(any());
    }

    @Test
    @DisplayName("有活在跑的时候不重探")
    void skipsReprobeWhileBusy() {
        when(occupancy.sync(1L)).thenReturn(1);
        // 用一个真实存在的可执行文件，把流程推到重探那一步
        monitor.refreshOne(agent(AgentStatus.BUSY, "/bin/sh", LocalDateTime.now().minusHours(5)), true);

        // AgentProbe 会真发一条 prompt，和正在跑的任务抢同一个 ACP 连接
        verify(discovery, never()).discoverOne(any());
    }

    @Test
    @DisplayName("上次检查还很近就不重探")
    void skipsReprobeWhenFresh() {
        when(occupancy.sync(1L)).thenReturn(0);
        monitor.refreshOne(agent(AgentStatus.ONLINE, "/bin/sh", LocalDateTime.now().minusMinutes(1)), true);

        verify(discovery, never()).discoverOne(any());
    }

    @Test
    @DisplayName("超过间隔就真重探一次")
    void reprobesWhenStale() {
        when(occupancy.sync(1L)).thenReturn(0);
        monitor.refreshOne(agent(AgentStatus.ONLINE, "/bin/sh", LocalDateTime.now().minusHours(2)), true);

        verify(discovery).discoverOne(any());
    }

    @Test
    @DisplayName("关掉重探时只做轻层检查")
    void reprobeDisabledOnlyChecksLightly() {
        ReflectionTestUtils.setField(monitor, "reprobeMinutes", 0);
        when(occupancy.sync(1L)).thenReturn(0);

        monitor.refreshOne(agent(AgentStatus.ONLINE, "/bin/sh", LocalDateTime.now().minusDays(3)), true);

        verify(discovery, never()).discoverOne(any());
        // 轻层该做的还是要做：占用照写
        verify(occupancy).sync(1L);
    }

    @Test
    @DisplayName("状态迁移没命中就放弃，不覆盖别人的结论")
    void conditionalUpdateMissGivesUp() {
        when(occupancy.sync(1L)).thenReturn(0);
        // 返回 0 表示这一行刚被别的线程改过
        when(registryMapper.transitionStatus(anyLong(), anyString(), anyString())).thenReturn(0);

        monitor.refreshOne(agent(AgentStatus.ONLINE, "/nonexistent/x", LocalDateTime.now()), false);

        // 没命中就不该再写错误信息、也不该记历史 —— 那个状态已经不归这一轮管了
        verify(registryMapper, never()).updateLastError(anyLong(), anyString());
        verify(historyMapper, never()).insert(any(AgentStatusHistory.class));
    }

    @Test
    @DisplayName("状态没变化时只刷错误信息，不刷历史")
    void sameStatusOnlyUpdatesError() {
        when(occupancy.sync(1L)).thenReturn(0);

        monitor.refreshOne(agent(AgentStatus.NOT_INSTALLED, "/nonexistent/x", LocalDateTime.now()), false);

        verify(registryMapper).updateLastError(eq(1L), anyString());
        verify(registryMapper, never()).transitionStatus(anyLong(), anyString(), anyString());
        verify(historyMapper, never()).insert(any(AgentStatusHistory.class));
    }

    @Test
    @DisplayName("可执行路径为空不当成丢失")
    void blankPathIsNotMissing() {
        when(occupancy.sync(1L)).thenReturn(0);

        monitor.refreshOne(agent(AgentStatus.ONLINE, null, LocalDateTime.now()), false);

        // 靠 relay/内置模型的 Agent 可能没有独立可执行文件，那是探测层该下结论的事
        verify(registryMapper, never()).transitionStatus(anyLong(), anyString(), anyString());
        verify(registryMapper, never()).updateLastError(anyLong(), anyString());
    }

    @Test
    @DisplayName("读注册表失败不会让定时任务死掉")
    void dbFailureDoesNotKillSchedule() {
        when(registryMapper.selectEnabled()).thenThrow(new RuntimeException("connection reset"));

        // 抛出去的话这个 @Scheduled 方法会被 Spring 永久停用
        monitor.tick();

        verify(registryMapper).selectEnabled();
    }

    @Test
    @DisplayName("单个 Agent 出错不影响其它 Agent 的巡检")
    void oneFailureDoesNotStopOthers() {
        AgentRegistry bad = agent(AgentStatus.ONLINE, "/nonexistent/x", LocalDateTime.now());
        AgentRegistry good = agent(AgentStatus.ONLINE, "/nonexistent/y", LocalDateTime.now());
        good.setId(2L);
        good.setAgentKey("codex");
        when(registryMapper.selectEnabled()).thenReturn(List.of(bad, good));
        when(occupancy.sync(1L)).thenThrow(new RuntimeException("boom"));
        when(occupancy.sync(2L)).thenReturn(0);

        monitor.tick();

        verify(occupancy).sync(2L);
    }
}
