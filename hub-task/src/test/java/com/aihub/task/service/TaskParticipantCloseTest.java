package com.aihub.task.service;

import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务收尾时，参战记录必须一起收尾。
 *
 * <p>这个缺陷的表现是"任务成功/已取消，但详情页的 Agent 那一栏还写着执行中"。
 * 因为它不影响任何计算结果，也不抛异常，所以只能靠这几个用例钉住。
 */
class TaskParticipantCloseTest {

    private HubTaskMapper taskMapper;
    private TaskAgentMapper taskAgentMapper;
    private AgentExecutionService executionService;
    private TaskService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        taskAgentMapper = mock(TaskAgentMapper.class);
        executionService = mock(AgentExecutionService.class);
        TaskStepMapper stepMapper = mock(TaskStepMapper.class);
        TaskLogMapper logMapper = mock(TaskLogMapper.class);
        service = new TaskService(taskMapper, stepMapper, taskAgentMapper, logMapper,
                mock(AgentRegistryMapper.class), mock(AgentCapabilityMapper.class),
                executionService, null, null);
    }

    private static TaskAgent participant(long id, String status) {
        TaskAgent ta = new TaskAgent();
        ta.setId(id);
        ta.setTaskId(9L);
        ta.setAgentId(1L);
        ta.setRole(TaskAgent.ROLE_PRIMARY);
        ta.setStatus(status);
        return ta;
    }

    private static TaskAgent withSession(long id, String status, Long sessionId) {
        TaskAgent ta = participant(id, status);
        ta.setSessionId(sessionId);
        return ta;
    }

    @Test
    @DisplayName("取消任务时，挂着的参战记录一起收尾成 CANCELLED")
    void cancelClosesParticipantsAsCancelled() {
        HubTask t = new HubTask();
        t.setId(9L);
        t.setTaskNo("TASK-10050");
        t.setStatus(TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-10050")).thenReturn(t);
        when(taskMapper.transition(9L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                participant(1L, TaskAgent.STATUS_RUNNING),
                participant(2L, TaskAgent.STATUS_ASSIGNED)));

        service.cancel("TASK-10050");

        verify(taskAgentMapper).updateStatus(1L, TaskAgent.STATUS_CANCELLED);
        verify(taskAgentMapper).updateStatus(2L, TaskAgent.STATUS_CANCELLED);
        // 取消不是失败，不能记 FAILED —— 否则 Agent 成功率会无故下降
        verify(taskAgentMapper, never()).updateStatus(1L, TaskAgent.STATUS_FAILED);
    }

    @Test
    @DisplayName("已经结束的参战记录不会被重复改写")
    void alreadyFinishedParticipantsUntouched() {
        HubTask t = new HubTask();
        t.setId(9L);
        t.setTaskNo("TASK-10051");
        t.setStatus(TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-10051")).thenReturn(t);
        when(taskMapper.transition(9L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                participant(3L, TaskAgent.STATUS_DONE),
                participant(4L, TaskAgent.STATUS_FAILED)));

        service.cancel("TASK-10051");

        verify(taskAgentMapper, never()).updateStatus(eq(3L), any());
        verify(taskAgentMapper, never()).updateStatus(eq(4L), any());
    }

    @Test
    @DisplayName("closeParticipants 返回实际收尾的条数，好写进日志")
    void closeReturnsCount() {
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                participant(1L, TaskAgent.STATUS_RUNNING),
                participant(2L, TaskAgent.STATUS_ASSIGNED),
                participant(3L, TaskAgent.STATUS_DONE)));
        assertEquals(2, service.closeParticipants(9L, TaskAgent.STATUS_SKIPPED));
    }

    @Test
    @DisplayName("taskId 为空时安全返回 0，不查库")
    void nullTaskIdIsSafe() {
        assertEquals(0, service.closeParticipants(null, TaskAgent.STATUS_SKIPPED));
        verify(taskAgentMapper, never()).selectByTask(any());
    }

    @Test
    @DisplayName("收尾用的目标状态不能是 ASSIGNED/RUNNING，否则等于没改")
    void closingToAssignedWouldBePointless() {
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(participant(1L, TaskAgent.STATUS_RUNNING)));
        // 这里只验证方法照实执行；真正的约束是调用方不该这么传。
        // 写这条是为了留个记号：新增调用点时看一眼 toStatus 是不是终态。
        assertEquals(1, service.closeParticipants(9L, TaskAgent.STATUS_CANCELLED));
    }

    // ------------------------------------------------- 会话收尾（本次新增）

    @Test
    @DisplayName("收尾时把参战记录名下的会话一起关掉")
    void closesSessionsOfParticipants() {
        // 任务进终态后，会话留着没用；更糟的是它会让闲置进程回收器
        // 一直认为这个 Agent 还有活，子进程永远不释放。
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                withSession(1L, TaskAgent.STATUS_RUNNING, 501L),
                withSession(2L, TaskAgent.STATUS_ASSIGNED, 502L)));

        service.closeParticipants(9L, TaskAgent.STATUS_FAILED);

        verify(executionService).closeSessionById(501L);
        verify(executionService).closeSessionById(502L);
    }

    @Test
    @DisplayName("已经结束的参战记录，名下的会话照样要关")
    void closesSessionEvenIfParticipantAlreadyDone() {
        // 成功路径上主执行者早被置成 DONE 了，但它的会话同样是开着的。
        // 关会话只看 session_id 有没有值，不看参战记录的当前状态。
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                withSession(1L, TaskAgent.STATUS_DONE, 601L)));

        service.closeParticipants(9L, TaskAgent.STATUS_SKIPPED);

        verify(executionService).closeSessionById(601L);
    }

    @Test
    @DisplayName("没有 session_id 的记录跳过，不拿 null 去查库")
    void skipsRecordsWithoutSession() {
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                withSession(1L, TaskAgent.STATUS_RUNNING, null)));

        service.closeParticipants(9L, TaskAgent.STATUS_CANCELLED);

        verify(executionService, never()).closeSessionById(any());
    }

    @Test
    @DisplayName("单条会话关不掉不能把整个任务收尾带崩")
    void sessionCloseFailureDoesNotBreakTeardown() {
        // 最坏后果只是那条会话多活一会儿，回收器还会再来一次；
        // 而"任务已经成功但收尾抛异常"会让调用方把任务判成失败，那才是真事故。
        when(taskAgentMapper.selectByTask(9L)).thenReturn(List.of(
                withSession(1L, TaskAgent.STATUS_RUNNING, 701L),
                withSession(2L, TaskAgent.STATUS_RUNNING, 702L)));
        when(executionService.closeSessionById(701L)).thenThrow(new RuntimeException("ACP 忙"));

        assertEquals(2, service.closeParticipants(9L, TaskAgent.STATUS_FAILED));
        verify(executionService).closeSessionById(702L);
    }
}
