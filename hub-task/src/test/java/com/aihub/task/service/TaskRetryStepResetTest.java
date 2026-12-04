package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.entity.TaskStatus;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重试时步骤如何重置。
 *
 * <p>这里钉住一个真实踩过的坑：任务"步骤全成功、卡在验收"时（最常见的就是
 * {@code mvn compile} 编译不过），失败后重试如果只重置"未成功的步骤"，
 * 那就一个都不会重置 —— 重试直接跳过全部步骤、拿同一份没修过的代码再编译一次，
 * 21 毫秒内以同样的原因再次失败，界面上看起来"重试了但没用"。
 */
class TaskRetryStepResetTest {

    private HubTaskMapper taskMapper;
    private TaskStepMapper stepMapper;
    private TaskLogMapper logMapper;
    private TaskService service;
    private HubTask task;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        stepMapper = mock(TaskStepMapper.class);
        TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
        logMapper = mock(TaskLogMapper.class);
        AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
        AgentCapabilityMapper capabilityMapper = mock(AgentCapabilityMapper.class);
        AgentExecutionService executionService = mock(AgentExecutionService.class);

        service = new TaskService(taskMapper, stepMapper, taskAgentMapper, logMapper,
                agentMapper, capabilityMapper, executionService, null,
                // 幂等回查：这些用例不触发撞键路径，传 null 即可（create 里有判空）
                null);

        task = new HubTask();
        task.setId(11L);
        task.setTaskNo("TASK-20001");
        task.setStatus(TaskStatus.FAILED);
        task.setRetryCount(0);
        task.setMaxRetry(2);
        when(taskMapper.selectByNo("TASK-20001")).thenReturn(task);
        when(taskMapper.transition(anyLong(), anyString(), anyString())).thenReturn(1);
    }

    private TaskStep step(int seq, String status) {
        TaskStep s = new TaskStep();
        s.setId((long) seq);
        s.setSeq(seq);
        s.setStatus(status);
        return s;
    }

    @Test
    @DisplayName("验收失败（步骤全成功）时，重试必须把所有步骤重做")
    void resetsAllStepsWhenFailedAtVerification() {
        List<TaskStep> steps = new ArrayList<>(List.of(
                step(1, TaskStep.SUCCESS), step(2, TaskStep.SUCCESS)));
        when(stepMapper.selectByTask(11L)).thenReturn(steps);

        service.retry("TASK-20001");

        verify(stepMapper).updateStatus(1L, TaskStep.PENDING);
        verify(stepMapper).updateStatus(2L, TaskStep.PENDING);
    }

    @Test
    @DisplayName("一般步骤失败时，只重置没成功的那几步（已成功的不重跑）")
    void keepsSuccessfulStepsWhenAStepFailed() {
        List<TaskStep> steps = new ArrayList<>(List.of(
                step(1, TaskStep.SUCCESS), step(2, TaskStep.FAILED), step(3, TaskStep.PENDING)));
        when(stepMapper.selectByTask(11L)).thenReturn(steps);

        service.retry("TASK-20001");

        verify(stepMapper, never()).updateStatus(eq(1L), anyString());
        verify(stepMapper).updateStatus(2L, TaskStep.PENDING);
        verify(stepMapper).updateStatus(3L, TaskStep.PENDING);
    }

    @Test
    @DisplayName("重做全部步骤时日志要写明原因，否则看不出和普通重试的区别")
    void logsWhyAllStepsAreRedone() {
        when(stepMapper.selectByTask(11L)).thenReturn(
                new ArrayList<>(List.of(step(1, TaskStep.SUCCESS))));

        service.retry("TASK-20001");

        ArgumentCaptor<TaskLog> captor = ArgumentCaptor.forClass(TaskLog.class);
        verify(logMapper, org.mockito.Mockito.atLeastOnce()).insert(captor.capture());
        String all = captor.getAllValues().stream()
                .map(TaskLog::getContent).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(all.contains("验收"), "日志要说明这次是验收阶段失败、步骤全部重做：" + all);
    }

    @Test
    @DisplayName("重试计数从库里读的值加一，日志里不会永远写第 1 次")
    void incrementsRetryCount() {
        task.setRetryCount(1);
        when(stepMapper.selectByTask(11L)).thenReturn(
                new ArrayList<>(List.of(step(1, TaskStep.FAILED))));

        HubTask r = service.retry("TASK-20001");

        assertEquals(2, r.getRetryCount());
        verify(taskMapper).bumpRetry(11L);
    }

    @Test
    @DisplayName("重试要清掉上一轮的合并结果，否则成功任务上还挂着上一次的'合并失败'")
    void clearsPreviousMergeResult() {
        task.setMergeStatus("FAILED");
        task.setMergeSha(null);
        task.setMergeNote("主工作副本在别的分支上");
        when(stepMapper.selectByTask(11L)).thenReturn(
                new ArrayList<>(List.of(step(1, TaskStep.FAILED))));

        HubTask r = service.retry("TASK-20001");

        verify(taskMapper).clearMergeResult(11L);
        assertNull(r.getMergeStatus(), "重试后内存对象也要清干净，否则同一轮日志里还带着旧结论");
        assertNull(r.getMergeNote());
    }

    @Test
    @DisplayName("已成功的任务不允许重试（避免覆盖已验证的结果）")
    void refusesToRetrySuccessfulTask() {
        task.setStatus(TaskStatus.SUCCESS);

        assertThrows(RuntimeException.class, () -> service.retry("TASK-20001"));
        verify(taskMapper, never()).bumpRetry(anyLong());
    }

    @Test
    @DisplayName("没有步骤的任务也不会炸（空列表不该被当成'全部成功'）")
    void handlesEmptyStepList() {
        when(stepMapper.selectByTask(11L)).thenReturn(new ArrayList<>());

        service.retry("TASK-20001");

        verify(stepMapper, never()).updateStatus(anyLong(), anyString());
    }
}
