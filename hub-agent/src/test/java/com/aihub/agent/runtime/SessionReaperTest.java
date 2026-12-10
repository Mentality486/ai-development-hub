package com.aihub.agent.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.mapper.AgentSessionMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 闲置回收的判据测试。
 *
 * <p>这个回收器会真的关会话、真的杀 Agent 子进程，判错一次就是「用户正在跑的任务
 * 中途被打断」。所以每条边界都用假数据钉死，不靠「跑一次看着没事」。
 *
 * <p>这里覆盖的是<b>判据</b>，不是 SQL 本身 —— {@code selectIdle} 的 WHERE 条件
 * （只挑 ACTIVE、按 last_active_at 排序）只被间接钉住了入参，SQL 语义仍需实机验证。
 */
class SessionReaperTest {

    private AgentSessionMapper sessionMapper;
    private AgentExecutionService executionService;
    private AgentProcessPool pool;
    private SessionReaper reaper;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(AgentSessionMapper.class);
        executionService = mock(AgentExecutionService.class);
        pool = mock(AgentProcessPool.class);
        reaper = new SessionReaper(sessionMapper, executionService, pool);
        ReflectionTestUtils.setField(reaper, "sessionIdleMinutes", 60);
        ReflectionTestUtils.setField(reaper, "reapProcesses", true);
    }

    private static AgentSession session(long id, String agentKey, String status) {
        AgentSession s = new AgentSession();
        s.setId(id);
        s.setAgentKey(agentKey);
        s.setStatus(status);
        s.setAcpSessionId("ses_" + id);
        return s;
    }

    @Test
    @DisplayName("闲置会话逐条关闭，关成功几条就报几条")
    void closesIdleSessions() {
        when(sessionMapper.selectIdle(any(), anyInt())).thenReturn(List.of(
                session(1L, "claude", AgentSession.STATUS_ACTIVE),
                session(2L, "codex", AgentSession.STATUS_ACTIVE)));
        when(executionService.closeSessionById(1L)).thenReturn(true);
        when(executionService.closeSessionById(2L)).thenReturn(true);

        assertEquals(2, reaper.reapIdleSessions());
    }

    @Test
    @DisplayName("已经关掉的会话不重复关，也不计入条数")
    void alreadyClosedNotCounted() {
        // closeSessionById 对 CLOSED 返回 false（幂等）。回收器和任务收尾可能同时
        // 碰到同一条，两边都发 session/close 会让 Agent 报 session not found。
        when(sessionMapper.selectIdle(any(), anyInt())).thenReturn(List.of(
                session(1L, "claude", AgentSession.STATUS_ACTIVE)));
        when(executionService.closeSessionById(1L)).thenReturn(false);

        assertEquals(0, reaper.reapIdleSessions());
    }

    @Test
    @DisplayName("阈值是「现在往前 N 分钟」，不是「今天零点」之类")
    void idleQueryUsesThreshold() {
        ReflectionTestUtils.setField(reaper, "sessionIdleMinutes", 60);
        when(sessionMapper.selectIdle(any(), anyInt())).thenReturn(List.of());

        LocalDateTime before = LocalDateTime.now();
        reaper.reapIdleSessions();
        LocalDateTime after = LocalDateTime.now();

        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(sessionMapper).selectIdle(captor.capture(), anyInt());
        LocalDateTime cutoff = captor.getValue();
        // cutoff 必须落在 [before-60min-1s, after-60min+1s] 之间
        assertFalse(cutoff.isBefore(before.minusMinutes(60).minusSeconds(1)));
        assertFalse(cutoff.isAfter(after.minusMinutes(60).plusSeconds(1)));
    }

    @Test
    @DisplayName("阈值配成 0 就是关掉这个功能，一次库都不查")
    void zeroThresholdDisables() {
        ReflectionTestUtils.setField(reaper, "sessionIdleMinutes", 0);

        assertEquals(0, reaper.reapIdleSessions());
        verify(sessionMapper, never()).selectIdle(any(), anyInt());
    }

    @Test
    @DisplayName("单条关闭失败不能拖垮整轮")
    void oneFailureDoesNotAbortBatch() {
        when(sessionMapper.selectIdle(any(), anyInt())).thenReturn(List.of(
                session(1L, "claude", AgentSession.STATUS_ACTIVE),
                session(2L, "codex", AgentSession.STATUS_ACTIVE),
                session(3L, "opencode", AgentSession.STATUS_ACTIVE)));
        when(executionService.closeSessionById(1L)).thenThrow(new RuntimeException("ACP 忙"));
        when(executionService.closeSessionById(2L)).thenReturn(true);
        when(executionService.closeSessionById(3L)).thenReturn(true);

        assertEquals(2, reaper.reapIdleSessions());
    }

    @Test
    @DisplayName("还有打开会话的 Agent 进程必须留着")
    void processWithOpenSessionKept() {
        when(pool.runningAgentKeys()).thenReturn(Set.of("claude"));
        when(sessionMapper.selectOpenByKey("claude")).thenReturn(1);

        assertEquals(0, reaper.reapIdleProcesses());
        verify(pool, never()).evict(any());
    }

    @Test
    @DisplayName("一条打开会话都不剩的 Agent 进程才回收")
    void processWithoutOpenSessionEvicted() {
        when(pool.runningAgentKeys()).thenReturn(Set.of("claude", "codex"));
        when(sessionMapper.selectOpenByKey("claude")).thenReturn(0);
        when(sessionMapper.selectOpenByKey("codex")).thenReturn(2);

        assertEquals(1, reaper.reapIdleProcesses());
        verify(pool).evict("claude");
        verify(pool, never()).evict("codex");
    }

    @Test
    @DisplayName("进程回收可以单独关掉")
    void processReapCanBeDisabled() {
        ReflectionTestUtils.setField(reaper, "reapProcesses", false);

        assertEquals(0, reaper.reapIdleProcesses());
        verify(pool, never()).runningAgentKeys();
    }

    @Test
    @DisplayName("库挂了 tick 也不能往外抛 —— 抛一次 @Scheduled 就被永久停用")
    void tickSwallowsDatabaseFailure() {
        // 本项目在审批过期任务上踩过这个坑：@Scheduled 方法抛异常后 Spring
        // 会把它永久停用，而「回收器悄悄停了」和「没有回收器」在页面上看不出区别。
        when(sessionMapper.selectIdle(any(), anyInt())).thenThrow(new RuntimeException("DB down"));
        when(pool.runningAgentKeys()).thenThrow(new RuntimeException("DB down"));

        boolean threw = false;
        try {
            reaper.tick();
        } catch (RuntimeException e) {
            threw = true;
        }
        assertFalse(threw, "tick 不该把异常抛出去");
    }

    @Test
    @DisplayName("会话回收炸了也不耽误进程回收")
    void sessionFailureDoesNotBlockProcessReap() {
        when(sessionMapper.selectIdle(any(), anyInt())).thenThrow(new RuntimeException("DB down"));
        when(pool.runningAgentKeys()).thenReturn(Set.of("claude"));
        when(sessionMapper.selectOpenByKey("claude")).thenReturn(0);

        reaper.tick();

        verify(pool).evict("claude");
    }

    @Test
    @DisplayName("进程回收炸了也不影响下一轮会话回收（tick 两段互相隔离）")
    void processFailureIsolated() {
        when(sessionMapper.selectIdle(any(), anyInt())).thenReturn(List.of(
                session(1L, "claude", AgentSession.STATUS_ACTIVE)));
        when(executionService.closeSessionById(1L)).thenReturn(true);
        when(pool.runningAgentKeys()).thenThrow(new RuntimeException("pool down"));

        reaper.tick();

        verify(executionService).closeSessionById(1L);
    }
}
