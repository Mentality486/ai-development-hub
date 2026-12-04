package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重试时复核者必须被放回 ASSIGNED。
 *
 * <p>这里钉住一次端到端实测抓到的真实事故（TASK-10120）：
 * 第一轮复核者判定「有问题」→ 任务失败 → 自动换将重试 → 第二轮编译和测试都通过了，
 * 但日志里写着「复核者上一次已经执行过（状态 RUNNING），本轮不重复复核」，
 * 任务就这样成功了。那条「有问题」的结论等于从没说过。
 *
 * <p>根因不在 ReviewPlanner —— 它只挑 ASSIGNED 的人是对的（同一轮内不该反复复核），
 * 根因是重试路径从没把上一轮的 DONE/FAILED/RUNNING 状态清掉。所以修在 retry() 里。
 */
class TaskRetryReviewerResetTest {

    private HubTaskMapper taskMapper;
    private TaskStepMapper stepMapper;
    private TaskAgentMapper taskAgentMapper;
    private TaskLogMapper logMapper;
    private TaskService service;
    private HubTask task;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        stepMapper = mock(TaskStepMapper.class);
        taskAgentMapper = mock(TaskAgentMapper.class);
        logMapper = mock(TaskLogMapper.class);
        AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
        AgentCapabilityMapper capabilityMapper = mock(AgentCapabilityMapper.class);
        AgentExecutionService executionService = mock(AgentExecutionService.class);

        service = new TaskService(taskMapper, stepMapper, taskAgentMapper, logMapper,
                agentMapper, capabilityMapper, executionService, null, null);

        task = new HubTask();
        task.setId(105L);
        task.setTaskNo("TASK-20120");
        task.setStatus(TaskStatus.FAILED);
        task.setRetryCount(0);
        task.setMaxRetry(2);
        when(taskMapper.selectByNo("TASK-20120")).thenReturn(task);
        when(taskMapper.transition(anyLong(), anyString(), anyString())).thenReturn(1);
        when(stepMapper.selectByTask(105L)).thenReturn(
                new ArrayList<>(List.of(step(1, TaskStep.SUCCESS))));
    }

    private static TaskStep step(int seq, String status) {
        TaskStep s = new TaskStep();
        s.setId((long) seq);
        s.setSeq(seq);
        s.setStatus(status);
        return s;
    }

    @Test
    @DisplayName("重试必须把复核者放回 ASSIGNED —— 否则上一轮'有问题'的结论会被忘掉")
    void retryResetsReviewerToAssigned() {
        when(taskAgentMapper.resetRoleStatus(105L, TaskAgent.ROLE_REVIEWER,
                TaskAgent.STATUS_ASSIGNED)).thenReturn(1);

        service.retry("TASK-20120");

        verify(taskAgentMapper).resetRoleStatus(105L, TaskAgent.ROLE_REVIEWER,
                TaskAgent.STATUS_ASSIGNED);
    }

    @Test
    @DisplayName("重置的是复核者，不是主执行 Agent —— 主 Agent 由换将逻辑新建记录")
    void onlyReviewerRoleIsReset() {
        service.retry("TASK-20120");

        verify(taskAgentMapper, org.mockito.Mockito.never())
                .resetRoleStatus(anyLong(), eq(TaskAgent.ROLE_PRIMARY), anyString());
    }

    @Test
    @DisplayName("日志要写明复核者已重置，否则看不出这轮会不会复核")
    void logsThatReviewerWasReset() {
        when(taskAgentMapper.resetRoleStatus(105L, TaskAgent.ROLE_REVIEWER,
                TaskAgent.STATUS_ASSIGNED)).thenReturn(1);

        service.retry("TASK-20120");

        String all = allLogs();
        assertTrue(all.contains("复核者已重置"), "日志要说明这轮会重新复核：" + all);
    }

    @Test
    @DisplayName("没有复核者参与的任务不谎报'已重置'")
    void noReviewerMeansNoMisleadingLog() {
        when(taskAgentMapper.resetRoleStatus(105L, TaskAgent.ROLE_REVIEWER,
                TaskAgent.STATUS_ASSIGNED)).thenReturn(0);

        service.retry("TASK-20120");

        assertFalse(allLogs().contains("复核者已重置"),
                "没有复核者记录时不该写'复核者已重置'：" + allLogs());
    }

    private String allLogs() {
        ArgumentCaptor<TaskLog> captor = ArgumentCaptor.forClass(TaskLog.class);
        verify(logMapper, atLeastOnce()).insert(captor.capture());
        return captor.getAllValues().stream()
                .map(TaskLog::getContent).reduce("", (a, b) -> a + "\n" + b);
    }
}
