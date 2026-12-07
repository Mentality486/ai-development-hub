package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 体检报告 P0-3：Agent 忙的时候，任务该排队而不是判死。
 *
 * <p>修复前的链路是：{@code createSession} 抛 {@code AGENT_BUSY} →
 * {@code executeStep} 的 catch 把它吞成一句失败原因 → {@code runTask} 判定"步骤执行失败"
 * → {@code failTask}。
 *
 * <p>而本来就有"Agent 被占了就退回队列、不消耗重试次数"的保护，写在
 * {@code runTask} 开头，判据是 {@code !AgentStatus.dispatchable(status)}。
 * 它只在状态不是 ONLINE 时触发 —— 并发那一刻这个 Agent 的状态恰恰还是 ONLINE
 * （忙碌从来不落库），于是这条保护在最常见的场景下一次都不生效。
 *
 * <p>后果不只是"多失败一次"：{@code failTask} 会把任务彻底判死，还会消耗一次
 * 自动重试机会。两个任务同时进来、恰好选了同一个 Agent，其中一个就从"排队等两分钟"
 * 变成了"失败"。
 */
class TaskAgentBusyQueueTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);

    private TaskDispatcher dispatcher() {
        TaskDispatcher d = new TaskDispatcher(
                taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper,
                executionService, taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
        ReflectionTestUtils.setField(d, "enabled", true);
        return d;
    }

    private HubTask runningTask() {
        HubTask t = new HubTask();
        t.setId(21L);
        t.setTaskNo("TASK-21001");
        t.setStatus(TaskStatus.QUEUED);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("改点东西");
        t.setPrimaryAgentId(2L);
        t.setWorktreePath("/tmp/wt/task-21001");
        return t;
    }

    private AgentRegistry onlineAgent() {
        AgentRegistry a = new AgentRegistry();
        a.setId(2L);
        a.setAgentKey("codex");
        a.setDisplayName("Codex CLI");
        // 关键前提：状态是 ONLINE。忙碌不落库，所以并发那一刻它看起来完全空闲。
        a.setStatus(AgentStatus.ONLINE);
        a.setEnabled(true);
        a.setMaxConcurrency(1);
        return a;
    }

    private TaskStep step() {
        TaskStep s = new TaskStep();
        s.setId(51L);
        s.setTaskId(21L);
        s.setSeq(1);
        s.setTitle("实现");
        s.setDescription("实现需求");
        s.setStatus(TaskStep.PENDING);
        return s;
    }

    @Test
    @DisplayName("Agent 忙时任务退回队列，不判失败")
    void busyQueuesInsteadOfFailing() {
        HubTask task = runningTask();
        when(taskMapper.selectById(21L)).thenReturn(task);
        when(agentMapper.selectById(2L)).thenReturn(onlineAgent());
        when(stepMapper.selectNextReady(21L)).thenReturn(step());
        when(stepMapper.countByTask(21L)).thenReturn(1);
        when(executionService.createSession(eq("codex"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_BUSY, "已达最大并发 1，有任务正在执行，请等它结束或先取消"));

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task);

        // 退回队列，不是失败
        verify(taskService).transition(any(HubTask.class), eq(TaskStatus.QUEUED));
        // 步骤退回 PENDING，下一次重新领
        verify(stepMapper).updateStatus(51L, TaskStep.PENDING);
        // 关键：绝不能判失败
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
    }

    @Test
    @DisplayName("忙的时候不消耗自动重试次数")
    void busyDoesNotBurnRetry() {
        HubTask task = runningTask();
        when(taskMapper.selectById(21L)).thenReturn(task);
        when(agentMapper.selectById(2L)).thenReturn(onlineAgent());
        when(stepMapper.selectNextReady(21L)).thenReturn(step());
        when(stepMapper.countByTask(21L)).thenReturn(1);
        when(executionService.createSession(eq("codex"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_BUSY, "已达最大并发 1"));

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task);

        // autoRetry 在 failTask 里。没进 failTask 就不会动 retry_count ——
        // "排队"和"重试"是两件事：前者只是等，后者是重做一遍。
        verify(taskMapper, never()).bumpRetry(anyLong());
    }

    @Test
    @DisplayName("忙记成 warn 不记成 error")
    void busyLoggedAsWarning() {
        HubTask task = runningTask();
        when(taskMapper.selectById(21L)).thenReturn(task);
        when(agentMapper.selectById(2L)).thenReturn(onlineAgent());
        when(stepMapper.selectNextReady(21L)).thenReturn(step());
        when(stepMapper.countByTask(21L)).thenReturn(1);
        when(executionService.createSession(eq("codex"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_BUSY, "已达最大并发 1"));

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task);

        // 这不是故障。打成 ERROR 会让"今天有几个错误"的看板长期飘红，
        // 真正要看故障的人反而不看了。
        //
        // 断言必须钉在"级别"上而不是某句文案上：第一版写的是
        // never().log(..., "ERROR", contains("无法执行"))，结果把日志级别改成
        // ERROR、只把文案留着，测试照样绿 —— 钉文案等于没钉。
        verify(taskService).log(eq(21L), anyString(), eq("WARN"), contains("正忙"));
        verify(taskService, never()).log(eq(21L), anyString(), eq("ERROR"), anyString());
    }

    @Test
    @DisplayName("其它错误照旧判失败，不能被这句'忙'吞掉")
    void otherErrorsStillFail() {
        HubTask task = runningTask();
        when(taskMapper.selectById(21L)).thenReturn(task);
        when(agentMapper.selectById(2L)).thenReturn(onlineAgent());
        when(stepMapper.selectNextReady(21L)).thenReturn(step());
        when(stepMapper.countByTask(21L)).thenReturn(1);
        when(executionService.createSession(eq("codex"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_OFFLINE, "Agent 不在线"));

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task);

        verify(taskMapper, times(1)).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
    }

    @Test
    @DisplayName("按错误码认忙，不按消息文案认")
    void busyDetectedByCodeNotByText() {
        TaskDispatcher d = dispatcher();

        // 文案改了也要认得出
        assertTrue(method(d, new BusinessException(ErrorCode.AGENT_BUSY, "随便什么话")));
        // 别的错误码里即使出现"并发"字样也不能当成忙
        assertFalse(method(d, new BusinessException(ErrorCode.AGENT_OFFLINE, "已达最大并发 1")));
        // 不是业务异常的一律不算
        assertFalse(method(d, new RuntimeException("已达最大并发 1")));
    }

    private static boolean method(TaskDispatcher d, RuntimeException e) {
        return TaskDispatcher.isAgentBusy(e);
    }

    private static void assertTrue(boolean b) {
        org.junit.jupiter.api.Assertions.assertTrue(b);
    }

    private static void assertFalse(boolean b) {
        org.junit.jupiter.api.Assertions.assertFalse(b);
    }
}
