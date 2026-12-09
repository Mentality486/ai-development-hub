package com.aihub.task.service;

import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消和暂停必须真的把正在跑的 ACP 调用叫停。
 *
 * <p>修的是体检报告里的 M3：{@code TaskDispatcher} 只在两个步骤之间回头看状态，
 * 而一个步骤（一次 ACP run）可能跑半小时。以前 cancel/pause 只改库里的状态，
 * 这半小时里 Agent 还在改文件、mvn 还在编译，用户却已经看到「已取消」，
 * 过一会儿发现工作区真的多了改动 —— 那是最像"系统骗人"的一刻。
 *
 * <p>断言钉的是"有没有调 cancel"，不是"调了几次日志"，因为后者随便怎么改都能绿。
 */
class TaskInterruptTest {

    private HubTaskMapper taskMapper;
    private TaskLogMapper logMapper;
    private AgentExecutionService executionService;
    private TaskService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        logMapper = mock(TaskLogMapper.class);
        executionService = mock(AgentExecutionService.class);
        service = new TaskService(taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                logMapper,
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                executionService, null, null);
    }

    private static HubTask task(long id, String no, String status) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setStatus(status);
        return t;
    }

    @Test
    @DisplayName("取消正在跑的任务会向 Agent 发中止")
    void cancellingStopsTheRunningRun() {
        HubTask t = task(41L, "TASK-20041", TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-20041")).thenReturn(t);
        when(taskMapper.transition(41L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);
        when(executionService.runningRunIdsOf(41L)).thenReturn(List.of(700L));

        service.cancel("TASK-20041");

        verify(executionService).cancel(700L);
        assertEquals(TaskStatus.CANCELLED, t.getStatus());
    }

    @Test
    @DisplayName("多个执行同时在跑时每个都要停")
    void pausingStopsEveryRunningRun() {
        HubTask t = task(42L, "TASK-20042", TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-20042")).thenReturn(t);
        when(taskMapper.transition(42L, TaskStatus.RUNNING, TaskStatus.PAUSED)).thenReturn(1);
        when(executionService.runningRunIdsOf(42L)).thenReturn(List.of(701L, 702L));

        service.pause("TASK-20042");

        verify(executionService).cancel(701L);
        verify(executionService).cancel(702L);
        assertEquals(TaskStatus.PAUSED, t.getStatus());
    }

    @Test
    @DisplayName("叫不停也要把任务标成已取消，并把这件事写进任务日志")
    void failedInterruptStillCancelsTheTask() {
        HubTask t = task(43L, "TASK-20043", TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-20043")).thenReturn(t);
        when(taskMapper.transition(43L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);
        when(executionService.runningRunIdsOf(43L)).thenReturn(List.of(703L));
        doThrow(new BusinessException(ErrorCode.TASK_STATE_INVALID, "该执行已结束，无法取消"))
                .when(executionService).cancel(703L);

        service.cancel("TASK-20043");

        // 用户点了取消，页面上就必须是已取消。反过来更糟：因为打断失败而
        // 还是「执行中」，他只能再点一次，而这次同样会失败。
        assertEquals(TaskStatus.CANCELLED, t.getStatus());
        verify(taskMapper).transition(43L, TaskStatus.RUNNING, TaskStatus.CANCELLED);

        ArgumentCaptor<TaskLog> rows = ArgumentCaptor.forClass(TaskLog.class);
        verify(logMapper, org.mockito.Mockito.atLeastOnce()).insert(rows.capture());
        String all = rows.getAllValues().stream()
                .map(r -> r.getContent() == null ? "" : r.getContent())
                .collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(all.contains("没能中止"),
                "叫不停这件事必须留痕，否则用户只知道『点过一次取消』而不知道它有没有停：\n" + all);
    }

    @Test
    @DisplayName("没有正在跑的执行就不发中止，也不要因此报错")
    void idleTaskNeedsNoInterrupt() {
        HubTask t = task(44L, "TASK-20044", TaskStatus.QUEUED);
        when(taskMapper.selectByNo("TASK-20044")).thenReturn(t);
        when(taskMapper.transition(44L, TaskStatus.QUEUED, TaskStatus.CANCELLED)).thenReturn(1);
        when(executionService.runningRunIdsOf(44L)).thenReturn(List.of());

        service.cancel("TASK-20044");

        verify(executionService, never()).cancel(anyLong());
        assertEquals(TaskStatus.CANCELLED, t.getStatus());
    }

    @Test
    @DisplayName("查不到正在跑的执行时也要能取消——查询失败不该挡住取消")
    void lookupFailureDoesNotBlockCancel() {
        HubTask t = task(45L, "TASK-20045", TaskStatus.RUNNING);
        when(taskMapper.selectByNo("TASK-20045")).thenReturn(t);
        when(taskMapper.transition(45L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);
        when(executionService.runningRunIdsOf(45L)).thenThrow(new IllegalStateException("内存结构被关了"));

        service.cancel("TASK-20045");

        assertEquals(TaskStatus.CANCELLED, t.getStatus());
        verify(executionService, never()).cancel(anyLong());
    }

    @Test
    @DisplayName("终态任务不许取消，也不该白跑一趟中止")
    void terminalTaskIsRejectedBeforeInterrupt() {
        HubTask t = task(46L, "TASK-20046", TaskStatus.SUCCESS);
        when(taskMapper.selectByNo("TASK-20046")).thenReturn(t);

        assertThrows(BusinessException.class, () -> service.cancel("TASK-20046"));

        verify(executionService, never()).runningRunIdsOf(anyLong());
        verify(executionService, never()).cancel(anyLong());
        verify(taskMapper, never()).transition(anyLong(), anyString(), anyString());
    }
}
