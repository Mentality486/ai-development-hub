package com.aihub.task.service;

import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 进终态必须补上 finished_at。
 *
 * <p>这个字段看起来只是"给页面显示一个时间"，实际是回收器的选人条件：
 * {@code worktree_cleaned_at IS NULL AND finished_at IS NOT NULL AND finished_at < ?}。
 * finished_at 空着的任务永远进不了候选集，它的 worktree 就永远删不掉——
 * 实测库里就这么挂着两条（TASK-10012 FAILED、TASK-10020 CANCELLED），
 * 目录早就不在了，记录还赖着。
 *
 * <p>根因是只有 TaskDispatcher 的两条收尾路径自己 setFinishedAt，
 * 而"人工取消"和"没有可调度的 Agent"这两条都只调 transition。
 * 所以断言钉在 transition 上，而不是钉在那两条路径上。
 */
class TaskFinishStampTest {

    private HubTaskMapper taskMapper;
    private TaskService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        service = new TaskService(taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class), null, null);
    }

    private static HubTask task(long id, String no, String status) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setStatus(status);
        return t;
    }

    @Test
    @DisplayName("进 CANCELLED 时补上 finished_at 并落库")
    void cancellingStampsFinishedAt() {
        HubTask t = task(9L, "TASK-10060", TaskStatus.RUNNING);
        when(taskMapper.transition(9L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(1);

        service.transition(t, TaskStatus.CANCELLED);

        ArgumentCaptor<LocalDateTime> at = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(taskMapper).markFinished(eq(9L), at.capture());
        assertNotNull(at.getValue(), "补的时间不能是 null，否则这一趟等于没做");
        assertEquals(at.getValue(), t.getFinishedAt(), "内存里那份也要跟着变，调用方后面还用");
    }

    @Test
    @DisplayName("进 FAILED 时同样补上——比如「没有可调度的 Agent」那条路")
    void failingStampsFinishedAt() {
        HubTask t = task(12L, "TASK-10012", TaskStatus.ANALYZING);
        when(taskMapper.transition(12L, TaskStatus.ANALYZING, TaskStatus.FAILED)).thenReturn(1);

        service.transition(t, TaskStatus.FAILED);

        verify(taskMapper).markFinished(eq(12L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("进 SUCCESS 时补上，成功任务也要能被回收")
    void succeedingStampsFinishedAt() {
        HubTask t = task(13L, "TASK-10013", TaskStatus.VERIFYING);
        when(taskMapper.transition(13L, TaskStatus.VERIFYING, TaskStatus.SUCCESS)).thenReturn(1);

        service.transition(t, TaskStatus.SUCCESS);

        verify(taskMapper).markFinished(eq(13L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("非终态迁移（排队、运行中）不许写完成时间")
    void nonTerminalTransitionLeavesFinishedAtAlone() {
        HubTask t = task(14L, "TASK-10014", TaskStatus.CREATED);
        when(taskMapper.transition(14L, TaskStatus.CREATED, TaskStatus.QUEUED)).thenReturn(1);

        service.transition(t, TaskStatus.QUEUED);

        verify(taskMapper, never()).markFinished(anyLong(), any());
        assertNull(t.getFinishedAt());
    }

    @Test
    @DisplayName("已经有完成时间的不覆盖——重试后再次成功，第一次的时间才算数")
    void existingFinishedAtIsNotOverwritten() {
        HubTask t = task(15L, "TASK-10015", TaskStatus.FAILED);
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 10, 0);
        t.setFinishedAt(first);
        when(taskMapper.transition(15L, TaskStatus.FAILED, TaskStatus.FAILED)).thenReturn(1);

        service.transition(t, TaskStatus.FAILED);

        // 不写库，也不改内存 —— 两个都不能动，否则页面上的完成时间会自己往前跳
        verify(taskMapper, never()).markFinished(anyLong(), any());
        assertEquals(first, t.getFinishedAt());
    }

    @Test
    @DisplayName("状态迁移被人抢先时抛错，且不许顺手补时间")
    void failedTransitionDoesNotStamp() {
        HubTask t = task(16L, "TASK-10016", TaskStatus.RUNNING);
        when(taskMapper.transition(16L, TaskStatus.RUNNING, TaskStatus.CANCELLED)).thenReturn(0);

        assertThrows(RuntimeException.class, () -> service.transition(t, TaskStatus.CANCELLED));

        verify(taskMapper, never()).markFinished(anyLong(), any());
    }

    @Test
    @DisplayName("作废审批单失败不影响补时间——终态是既成事实")
    void approvalCleanupFailureStillStamps() {
        HubTask t = task(17L, "TASK-10017", TaskStatus.WAITING_APPROVAL);
        when(taskMapper.transition(17L, TaskStatus.WAITING_APPROVAL, TaskStatus.CANCELLED)).thenReturn(1);

        service.transition(t, TaskStatus.CANCELLED);

        verify(taskMapper).markFinished(eq(17L), any(LocalDateTime.class));
    }
}
