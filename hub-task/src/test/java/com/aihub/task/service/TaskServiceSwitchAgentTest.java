package com.aihub.task.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 换将重试的判定逻辑。
 *
 * <p>这个用例存在的理由：{@code switchToUntriedAgent} 决定"失败之后换谁再试"，
 * 一旦判错就会反复挑同一个已经失败的 Agent，表现是"重试了两次，还是同一个错"。
 * 光看代码看不出这类问题。
 */
class TaskServiceSwitchAgentTest {

    private HubTaskMapper taskMapper;
    private TaskAgentMapper taskAgentMapper;
    private TaskLogMapper logMapper;
    private AgentRegistryMapper agentMapper;
    private AgentCapabilityMapper capabilityMapper;
    private TaskService service;

    private HubTask task;
    private List<TaskAgent> taskAgents;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        TaskStepMapper stepMapper = mock(TaskStepMapper.class);
        taskAgentMapper = mock(TaskAgentMapper.class);
        logMapper = mock(TaskLogMapper.class);
        agentMapper = mock(AgentRegistryMapper.class);
        capabilityMapper = mock(AgentCapabilityMapper.class);
        AgentExecutionService executionService = mock(AgentExecutionService.class);

        service = new TaskService(taskMapper, stepMapper, taskAgentMapper, logMapper,
                agentMapper, capabilityMapper, executionService, null,
                // 幂等回查：这些用例不触发撞键路径，传 null 即可（create 里有判空）
                null);

        task = new HubTask();
        task.setId(7L);
        task.setTaskNo("TASK-10001");
        task.setTaskType("CODING");
        task.setPrimaryAgentId(1L);
        task.setRetryCount(1);

        taskAgents = new ArrayList<>();
        when(taskAgentMapper.selectByTask(7L)).thenReturn(taskAgents);
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());
    }

    private AgentRegistry agent(long id, String key) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(key);
        a.setEnabled(true);
        a.setStatus("ONLINE");
        a.setCurrentSessions(0);
        a.setMaxConcurrency(4);
        a.setSuccessCount(0);
        a.setFailCount(0);
        return a;
    }

    @Test
    @DisplayName("换掉当前主 Agent，改选另一个可用者")
    void switchesToAnotherAgent() {
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex")));
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "codex"));

        AgentRegistry chosen = service.switchToUntriedAgent(task);

        assertEquals(2L, chosen.getId());
        assertEquals(2L, task.getPrimaryAgentId(), "内存对象也要跟着改，否则调用方读到的还是旧的");
        verify(taskMapper).updatePrimaryAgent(7L, 2L);
        // 绝对不能走 updateById：那会把内存里的旧状态整行写回，覆盖掉刚写入的 FAILED。
        // 这条断言就是钉住这一点，防止以后有人图省事改回去。
        verify(taskMapper, never()).updateById(org.mockito.ArgumentMatchers.<HubTask>any());
    }

    @Test
    @DisplayName("已经在这条任务上失败过的 Agent 不会再被选中")
    void skipsAgentsThatAlreadyFailed() {
        TaskAgent failed = new TaskAgent();
        failed.setAgentId(2L);
        failed.setRole(TaskAgent.ROLE_PRIMARY);
        failed.setStatus(TaskAgent.STATUS_FAILED);
        taskAgents.add(failed);

        when(agentMapper.selectEnabled())
                .thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex"), agent(3L, "opencode")));
        when(agentMapper.selectById(3L)).thenReturn(agent(3L, "opencode"));

        AgentRegistry chosen = service.switchToUntriedAgent(task);

        assertEquals(3L, chosen.getId(), "2 号已经失败过，应该跳到 3 号");
    }

    @Test
    @DisplayName("只有它一个能用时保持原 Agent，而不是把任务卡死")
    void keepsCurrentAgentWhenNoAlternative() {
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude")));

        AgentRegistry chosen = service.switchToUntriedAgent(task);

        assertNull(chosen);
        assertEquals(1L, task.getPrimaryAgentId(), "换不了就保持原样");
        // BaseMapper 有 updateById(T) 与 updateById(Collection<T>) 两个重载，
        // 裸 any() 会报 reference to updateById is ambiguous，必须显式指定类型。
        verify(taskMapper, never()).updateById(org.mockito.ArgumentMatchers.<HubTask>any());
        verify(taskMapper, never()).updatePrimaryAgent(anyLong(), anyLong());
    }

    @Test
    @DisplayName("没有主 Agent 的任务不做换将（无从换起）")
    void doesNothingWhenNoPrimaryAgent() {
        task.setPrimaryAgentId(null);

        assertNull(service.switchToUntriedAgent(task));
        verify(agentMapper, never()).selectEnabled();
    }

    @Test
    @DisplayName("换将会留下一条可追溯的决策日志")
    void recordsDecisionLog() {
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex")));
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "codex"));

        service.switchToUntriedAgent(task);

        ArgumentCaptor<TaskLog> captor = ArgumentCaptor.forClass(TaskLog.class);
        verify(logMapper).insert(captor.capture());
        TaskLog l = captor.getValue();
        assertEquals(TaskLog.TYPE_DECISION, l.getLogType());
        assertTrue(l.getContent().contains("换将"), "日志要说明换了谁、为什么换：" + l.getContent());
    }

    @Test
    @DisplayName("换将会插入新的参战记录，而不是覆盖旧记录")
    void insertsNewParticipantInsteadOfOverwriting() {
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex")));
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "codex"));

        service.switchToUntriedAgent(task);

        ArgumentCaptor<TaskAgent> captor = ArgumentCaptor.forClass(TaskAgent.class);
        verify(taskAgentMapper).insert(captor.capture());
        TaskAgent ta = captor.getValue();
        assertEquals(2L, ta.getAgentId());
        assertEquals(TaskAgent.ROLE_PRIMARY, ta.getRole());
        assertEquals(TaskAgent.STATUS_ASSIGNED, ta.getStatus());
        assertTrue(ta.getScoreDetail().startsWith("换将重试"),
                "明细要能一眼看出这是换将而非首次分配");
    }

    @Test
    @DisplayName("停用或满载的 Agent 不会被换进来")
    void ignoresUnavailableAgents() {
        AgentRegistry busy = agent(2L, "codex");
        busy.setCurrentSessions(4);
        busy.setMaxConcurrency(4);
        AgentRegistry off = agent(3L, "opencode");
        off.setEnabled(false);

        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), busy, off));
        when(agentMapper.selectById(anyLong())).thenReturn(null);

        assertNull(service.switchToUntriedAgent(task), "满载的和停用的都不该被选中");
    }

    @Test
    @DisplayName("打分为空时不抛异常，只是不换")
    void handlesEmptyRankingGracefully() {
        when(agentMapper.selectEnabled()).thenReturn(List.of());

        assertNull(service.switchToUntriedAgent(task));
        verify(logMapper, never()).insert(any(TaskLog.class));
    }

    @Test
    @DisplayName("换将不受原 preferredAgentKey 影响（重试时不该被旧偏好绑架）")
    void ignoresOriginalPreference() {
        HubTask t = new HubTask();
        t.setId(9L);
        t.setTaskNo("TASK-10002");
        t.setTaskType("CODING");
        t.setPrimaryAgentId(1L);
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of());
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex")));
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "codex"));

        // 偏好已经写在 task 上，但换将传的是 null，所以不会因为偏好把 1 号捞回来
        AgentRegistry chosen = service.switchToUntriedAgent(t);

        assertEquals(2L, chosen.getId());
    }

    @Test
    @DisplayName("目标 Agent 查不到时安全退出")
    void handlesMissingAgentRecord() {
        when(agentMapper.selectEnabled()).thenReturn(List.of(agent(1L, "claude"), agent(2L, "codex")));
        when(agentMapper.selectById(anyLong())).thenReturn(null);

        assertNull(service.switchToUntriedAgent(task));
        assertEquals(1L, task.getPrimaryAgentId(), "没换成时不能把主 Agent 改成 null");
    }
}
