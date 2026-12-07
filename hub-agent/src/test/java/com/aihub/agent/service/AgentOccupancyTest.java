package com.aihub.agent.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentSessionMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 占用投影的规则守卫。
 *
 * <p>这一组断言钉的是"什么时候该显示忙碌"。判据写错有两种方向，两个都很难看：
 * 判得太松（有活就喊忙）会把并发上限砍成 1，只有 max &gt; 1 的 Agent 才暴露；
 * 判得太紧（不看上限）则满载了还显示空闲，调度器继续派活、任务撞「已达最大并发」失败。
 */
class AgentOccupancyTest {

    private final AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
    private final AgentSessionMapper sessionMapper = mock(AgentSessionMapper.class);
    private final AgentOccupancy occupancy = new AgentOccupancy(registryMapper, sessionMapper);

    private AgentRegistry agent(long id, String status, Integer max) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey("claude-code");
        a.setStatus(status);
        a.setMaxConcurrency(max);
        return a;
    }

    @Test
    @DisplayName("占用数按 BUSY 会话重算，写回注册表")
    void syncWritesBusyCount() {
        // 用 3 而不是 1：写成 1 的话，"把 busy 写死成 1"这种坏法测不出来 ——
        // 写死的值和真实值恰好相等，测试就变成自证。
        when(sessionMapper.countBusyByAgent(1L)).thenReturn(3);
        when(registryMapper.selectById(1L)).thenReturn(agent(1L, AgentStatus.ONLINE, 4));

        int n = occupancy.sync(1L);

        assertEquals(3, n);
        verify(registryMapper).updateCurrentSessions(1L, 3);
    }

    @Test
    @DisplayName("达到上限才标忙碌，没到不标")
    void busyOnlyWhenFull() {
        when(sessionMapper.countBusyByAgent(1L)).thenReturn(1);
        when(registryMapper.selectById(1L)).thenReturn(agent(1L, AgentStatus.ONLINE, 2));

        occupancy.sync(1L);

        // 2 格只跑了 1 个：不该标忙碌。标了等于把上限砍成 1。
        verify(registryMapper, never()).transitionStatus(anyLong(), any(), any());
    }

    @Test
    @DisplayName("占满时从在线翻成忙碌")
    void flipsToBusyWhenFull() {
        when(sessionMapper.countBusyByAgent(1L)).thenReturn(2);
        when(registryMapper.selectById(1L)).thenReturn(agent(1L, AgentStatus.ONLINE, 2));

        occupancy.sync(1L);

        verify(registryMapper).transitionStatus(1L, AgentStatus.ONLINE, AgentStatus.BUSY);
    }

    @Test
    @DisplayName("空出来之后翻回在线")
    void flipsBackToOnlineWhenFree() {
        when(sessionMapper.countBusyByAgent(1L)).thenReturn(0);
        when(registryMapper.selectById(1L)).thenReturn(agent(1L, AgentStatus.BUSY, 1));

        occupancy.sync(1L);

        verify(registryMapper).transitionStatus(1L, AgentStatus.BUSY, AgentStatus.ONLINE);
    }

    @Test
    @DisplayName("异常状态不被并发变化抹掉")
    void doesNotTouchBrokenStatus() {
        when(sessionMapper.countBusyByAgent(1L)).thenReturn(5);
        when(registryMapper.selectById(1L)).thenReturn(agent(1L, AgentStatus.ERROR, 1));

        occupancy.sync(1L);

        // ERROR 是探测得出的结论，占用变化不该把它改回 ONLINE/BUSY
        verify(registryMapper, never()).transitionStatus(anyLong(), any(), any());
    }

    @Test
    @DisplayName("并发上限为空按 1 算，不按 0")
    void nullMaxCountsAsOne() {
        assertEquals(1, AgentOccupancy.safeMax(null));
        assertEquals(1, AgentOccupancy.safeMax(0));
        assertEquals(1, AgentOccupancy.safeMax(-3));
        assertEquals(4, AgentOccupancy.safeMax(4));
    }

    @Test
    @DisplayName("查库失败不外抛，也不写脏数")
    void dbFailureIsSwallowed() {
        when(sessionMapper.countBusyByAgent(1L)).thenThrow(new RuntimeException("connection reset"));

        int n = occupancy.sync(1L);

        assertEquals(-1, n);
        verify(registryMapper, never()).updateCurrentSessions(anyLong(), eq(0));
    }

    @Test
    @DisplayName("agentId 为空时什么都不做")
    void nullAgentIsNoop() {
        assertEquals(-1, occupancy.sync(null));
        verify(sessionMapper, never()).countBusyByAgent(anyLong());
    }

    @Test
    @DisplayName("注册表里查不到这个 Agent 时不抛异常")
    void missingAgentIsTolerated() {
        when(sessionMapper.countBusyByAgent(9L)).thenReturn(1);
        when(registryMapper.selectById(9L)).thenReturn(null);

        assertEquals(1, occupancy.sync(9L));
        verify(registryMapper).updateCurrentSessions(9L, 1);
    }
}
