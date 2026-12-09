package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 是我们叫它停的，就不该记成它没干成。
 *
 * <p>体检报告 M3 的第二半：光让 cancel/pause 发出 session/cancel 还不够。
 * 打断之后 Agent 那一轮 run 会落成 CANCELLED，而 {@code runTask} 的失败判断
 * 只认 {@code STATUS_SUCCESS}，于是走到"步骤失败"分支：
 * <pre>
 * markStepFailed(step, "执行未成功（CANCELLED）…");
 * failTask(task, "步骤 1 执行失败：…");
 * </pre>
 * 后果有三层，一层比一层难查：
 * <ol>
 *   <li>用户刚点了取消，任务详情页却写着"执行失败"，失败原因还指着一个
 *       他自己造成的状态；</li>
 *   <li>Agent 的成功率被扣掉一分 —— 明明是这个 Agent 听话停了；</li>
 *   <li>更糟的是 {@code autoRetry}：任务失败可能被自动重新入队。用户说不要了，
 *       几秒后它自己又跑起来了。</li>
 * </ol>
 */
class TaskCancelledRunTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);

    @Test
    @DisplayName("用户取消后 Agent 停下来：不算执行失败，也不许自动重试")
    void cancelledRunIsNotAFailure() {
        HubTask queued = task(41L, "TASK-41001", TaskStatus.QUEUED);
        HubTask running = task(41L, "TASK-41001", TaskStatus.RUNNING);
        HubTask cancelled = task(41L, "TASK-41001", TaskStatus.CANCELLED);
        // runTask 一共读三次：进门一次、循环顶上一次、步骤失败后确认状态一次
        when(taskMapper.selectById(41L)).thenReturn(queued, running, cancelled);
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "claude-code"));

        TaskStep step = step(71L, 41L);
        when(stepMapper.selectNextReady(41L)).thenReturn(step);
        when(stepMapper.countByTask(41L)).thenReturn(1);
        when(taskAgentMapper.selectByTask(41L)).thenReturn(List.of());

        AgentSession session = new AgentSession();
        session.setId(81L);
        session.setSessionKey("task-41-claude-code");
        session.setAcpSessionId("acp-81");
        when(executionService.createSession(eq("claude-code"), anyString(), anyString()))
                .thenReturn(session);

        AgentRun run = new AgentRun();
        run.setId(91L);
        run.setRunNo("RUN-91");
        run.setStatus(AgentRun.STATUS_RUNNING);
        when(executionService.startRun(anyString(), anyString(), anyLong(), anyString())).thenReturn(run);
        // cancel 之后 run 落成 CANCELLED
        AgentRun stopped = new AgentRun();
        stopped.setId(91L);
        stopped.setRunNo("RUN-91");
        stopped.setStatus(AgentRun.STATUS_CANCELLED);
        stopped.setStopReason("cancelled");
        when(runMapper.selectById(91L)).thenReturn(stopped);
        when(executionService.pendingApprovalOf(91L)).thenReturn(null);

        TaskDispatcher d = dispatcher();
        ReflectionTestUtils.invokeMethod(d, "runTask", queued);

        // 最要紧的一条：任务不能被判失败。
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.VERIFYING));
        // 步骤也不能被标成 FAILED —— 那会在详情页上留下一条"失败"的红线。
        // 注意这里不能断言 updateById 至少调过一次：真正的中止路径恰恰是一次都不调，
        // 步骤就停在 RUNNING 那一行上（取消不会恢复，没必要假装它还能跑）。
        ArgumentCaptor<TaskStep> steps = ArgumentCaptor.forClass(TaskStep.class);
        org.mockito.Mockito.verify(stepMapper, org.mockito.Mockito.atMost(1))
                .updateById(steps.capture());
        boolean anyFailed = steps.getAllValues().stream()
                .anyMatch(s -> TaskStep.FAILED.equals(s.getStatus()));
        assertEquals(false, anyFailed, "用户主动中止不该在步骤上留一条失败记录");

        // 取消之后步骤就停在原处，不要再退回 PENDING 制造"还能跑"的假象
        verify(stepMapper, never()).updateStatus(anyLong(), eq(TaskStep.PENDING));

        // 而且必须留一句话说明发生了什么，否则日志里只剩"开始执行"然后一片空白
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(taskService, org.mockito.Mockito.atLeastOnce())
                .log(anyLong(), anyString(), anyString(), texts.capture());
        String all = String.join("\n", texts.getAllValues());
        assertEquals(true, all.contains("被中止"),
                "中止这件事要写进任务日志，实际内容：\n" + all);
    }

    @Test
    @DisplayName("暂停也会让 run 落成 CANCELLED，但步骤要退回 PENDING 才能恢复")
    void pausedRunReturnsTheStepToPending() {
        HubTask queued = task(42L, "TASK-41002", TaskStatus.QUEUED);
        HubTask running = task(42L, "TASK-41002", TaskStatus.RUNNING);
        HubTask paused = task(42L, "TASK-41002", TaskStatus.PAUSED);
        when(taskMapper.selectById(42L)).thenReturn(queued, running, paused);
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "claude-code"));

        TaskStep step = step(72L, 42L);
        when(stepMapper.selectNextReady(42L)).thenReturn(step);
        when(stepMapper.countByTask(42L)).thenReturn(1);
        when(taskAgentMapper.selectByTask(42L)).thenReturn(List.of());

        AgentSession session = new AgentSession();
        session.setId(82L);
        session.setSessionKey("task-42-claude-code");
        session.setAcpSessionId("acp-82");
        when(executionService.createSession(eq("claude-code"), anyString(), anyString()))
                .thenReturn(session);

        AgentRun run = new AgentRun();
        run.setId(92L);
        run.setRunNo("RUN-92");
        run.setStatus(AgentRun.STATUS_RUNNING);
        when(executionService.startRun(anyString(), anyString(), anyLong(), anyString())).thenReturn(run);
        AgentRun stopped = new AgentRun();
        stopped.setId(92L);
        stopped.setRunNo("RUN-92");
        stopped.setStatus(AgentRun.STATUS_CANCELLED);
        when(runMapper.selectById(92L)).thenReturn(stopped);
        when(executionService.pendingApprovalOf(92L)).thenReturn(null);

        TaskDispatcher d = dispatcher();
        ReflectionTestUtils.invokeMethod(d, "runTask", queued);

        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        // 暂停是会恢复的，步骤退回 PENDING 才领得回来 —— 这一条与取消刻意不同
        verify(stepMapper).updateStatus(72L, TaskStep.PENDING);
    }

    @Test
    @DisplayName("取消那一刻恰好还挂着一张审批单：不许去改 WAITING_APPROVAL")
    void cancelDuringSuspensionDoesNotFightTheStateMachine() {
        HubTask queued = task(44L, "TASK-41004", TaskStatus.QUEUED);
        HubTask running = task(44L, "TASK-41004", TaskStatus.RUNNING);
        HubTask cancelled = task(44L, "TASK-41004", TaskStatus.CANCELLED);
        when(taskMapper.selectById(44L)).thenReturn(queued, running, cancelled);
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "claude-code"));

        TaskStep step = step(74L, 44L);
        when(stepMapper.selectNextReady(44L)).thenReturn(step);
        when(stepMapper.countByTask(44L)).thenReturn(1);
        when(taskAgentMapper.selectByTask(44L)).thenReturn(List.of());

        AgentSession session = new AgentSession();
        session.setId(84L);
        session.setSessionKey("task-44-claude-code");
        session.setAcpSessionId("acp-84");
        when(executionService.createSession(eq("claude-code"), anyString(), anyString()))
                .thenReturn(session);

        AgentRun paused = new AgentRun();
        paused.setId(94L);
        paused.setRunNo("RUN-94");
        paused.setStatus(AgentRun.STATUS_CANCELLED);
        when(executionService.startRun(anyString(), anyString(), anyLong(), anyString())).thenReturn(paused);
        when(runMapper.selectById(94L)).thenReturn(paused);
        // 这一轮确实产生了一张待审批单 —— 这正是顺序放反时会被踩到的那条路
        when(executionService.pendingApprovalOf(94L)).thenReturn("APR-42001");

        TaskDispatcher d = dispatcher();
        ReflectionTestUtils.invokeMethod(d, "runTask", queued);

        // 关键断言：任务已经是 CANCELLED，就不许再往 WAITING_APPROVAL 上改。
        // 改了会过渡失败，落成一句「无法写入挂起状态」的 WARN ——
        // 一次正常的取消在日志里长得像审批模块出了故障。
        verify(taskMapper, never()).setPendingApproval(anyLong(), anyString());
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.WAITING_APPROVAL));

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(taskService, org.mockito.Mockito.atLeastOnce())
                .log(anyLong(), anyString(), anyString(), texts.capture());
        String all = String.join("\n", texts.getAllValues());
        assertEquals(true, all.contains("被中止") && all.contains("不计为执行失败"),
                "要写成「用户叫停」，不能写成等审批或执行失败：\n" + all);
        assertEquals(false, all.contains("无法写入挂起状态"),
                "取消不该走挂起那条路：\n" + all);
    }

    private TaskDispatcher dispatcher() {
        TaskDispatcher d = new TaskDispatcher(
                taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper,
                executionService, taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
        ReflectionTestUtils.setField(d, "enabled", true);
        return d;
    }

    private HubTask task(long id, String no, String status) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setStatus(status);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("改点东西");
        t.setPrimaryAgentId(2L);
        t.setWorktreePath("/tmp/wt/" + no);
        return t;
    }

    private AgentRegistry agent(long id, String key) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(key);
        a.setStatus(AgentStatus.ONLINE);
        a.setEnabled(true);
        a.setMaxConcurrency(1);
        return a;
    }

    private TaskStep step(long id, long taskId) {
        TaskStep s = new TaskStep();
        s.setId(id);
        s.setTaskId(taskId);
        s.setSeq(1);
        s.setTitle("实现");
        s.setDescription("实现需求");
        s.setStatus(TaskStep.PENDING);
        return s;
    }
}
