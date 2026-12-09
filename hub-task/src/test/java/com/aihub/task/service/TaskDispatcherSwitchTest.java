package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import com.aihub.project.mapper.HubProjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 调度器停用时，手动建任务不能绕过开关。
 *
 * <p>{@code poll()} 检查了 {@code hub.task.enabled}，但页面建任务走的是
 * {@link TaskDispatcher#dispatchNow}，两条路各自判断。第一版只加了 poll() 的判断，
 * 结果"关掉调度器做维护"期间用户点一下新建，Agent 照样被拉起来 —— 开关形同虚设。
 *
 * <p>这里钉住的是：关掉开关后 {@code dispatchNow} 既不执行、也不改任务状态，
 * 任务留在 QUEUED 等开关打开后由轮询接走。
 */
class TaskDispatcherSwitchTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);

    private TaskDispatcher dispatcher(boolean enabled) {
        TaskDispatcher d = new TaskDispatcher(
                taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentRunMapper.class),
                executionService,
                mock(TaskService.class),
                mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class),
                null,
                null);
        ReflectionTestUtils.setField(d, "enabled", enabled);
        return d;
    }

    private HubTask queuedTask() {
        HubTask t = new HubTask();
        t.setId(9L);
        t.setTaskNo("TASK-90001");
        t.setStatus(TaskStatus.QUEUED);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("随便改点什么");
        return t;
    }

    @Test
    @DisplayName("调度器停用时，dispatchNow 不能拉起 Agent")
    void disabledDispatcherDoesNotRunTask() {
        TaskDispatcher d = dispatcher(false);
        d.dispatchNow(queuedTask());

        // 执行服务一次都不该被碰到
        verifyNoInteractions(executionService);
        // 状态也不该被改 —— 任务留在队列里等开关打开
        verify(taskMapper, never()).transition(any(), any(), anyString());
    }

    @Test
    @DisplayName("调度器停用时，poll 也不取任务")
    void disabledDispatcherDoesNotPoll() {
        TaskDispatcher d = dispatcher(false);
        d.poll();

        // 取队列的入口只有一个，钉住它。
        verify(taskMapper, never()).selectQueuedBatch(org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("调度器启用时，dispatchNow 正常往下走")
    void enabledDispatcherRunsTask() {
        TaskDispatcher d = dispatcher(true);
        HubTask t = queuedTask();
        when(taskMapper.selectById(9L)).thenReturn(t);
        // 没有主 Agent 时 runTask 会走"无可调度 Agent"分支并失败收尾，
        // 这里只关心它确实进了执行流程（读到任务即可），不关心后续结果。
        d.dispatchNow(t);
        // 用 atLeastOnce 而不是 times(1)：任务一旦真的跑起来，runTask / failTask /
        // publishOutcome 都会各自重读一次任务，次数是实现细节，不是这条用例要守的东西。
        // 这里只关心"确实进了执行流程"。
        verify(taskMapper, org.mockito.Mockito.timeout(2000).atLeastOnce()).selectById(9L);
    }
}
