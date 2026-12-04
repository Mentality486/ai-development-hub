package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.ApprovalDesk;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批挂起之后要有人接回来。
 *
 * <p>修复前的实际行为（体检 S7）：Agent 请求危险操作 → 建一张审批单 → 立刻告诉 Agent
 * "cancelled" → 任务判失败。人后来点"同意"，那张单只是从 PENDING 变成 APPROVED，
 * 没有任何代码把它接回任务。库里 7 张单里 3 张就是这么过期掉的。
 *
 * <p>这里钉住修复后的三段：<b>挂起</b>（步骤退回 PENDING、任务进 WAITING_APPROVAL、
 * 记下单号、不判失败）、<b>扫描</b>（查不到状态时继续等，既不通过也不驳回）、
 * <b>决定</b>（通过→重新入队；驳回/过期→失败且带"审批被驳回/审批过期"字样，
 * 好让自动重试别再去撞同一堵墙）。
 */
class TaskApprovalSweepTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);

    @SuppressWarnings("unchecked")
    private ObjectProvider<ApprovalDesk> deskProvider(ApprovalDesk desk) {
        ObjectProvider<ApprovalDesk> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(desk);
        return p;
    }

    private TaskDispatcher dispatcher(ApprovalDesk desk) {
        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper, agentMapper,
                runMapper, executionService, taskService, projectMapper, events, null, null,
                deskProvider(desk));
        ReflectionTestUtils.setField(d, "enabled", false);
        return d;
    }

    private HubTask waitingTask(String approvalNo) {
        HubTask t = new HubTask();
        t.setId(41L);
        t.setTaskNo("TASK-10041");
        t.setTitle("清空构建缓存");
        t.setStatus(TaskStatus.WAITING_APPROVAL);
        t.setPendingApprovalNo(approvalNo);
        return t;
    }

    // ---------- 挂起 ----------

    @Test
    @DisplayName("挂起时步骤退回 PENDING，任务记下审批单号")
    void suspendMarksStepAndTask() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        HubTask task = waitingTask(null);
        task.setStatus(TaskStatus.RUNNING);
        TaskStep step = new TaskStep();
        step.setId(7L);
        step.setSeq(1);

        ReflectionTestUtils.invokeMethod(d, "suspendForApproval", task, step, "APR-10009");

        // 步骤必须退回 PENDING：留在 RUNNING 的话 selectNextReady 永远选不中它，
        // 批准之后也没有任何步骤可跑，任务会安静地卡死。
        verify(stepMapper).updateStatus(7L, TaskStep.PENDING);
        verify(taskMapper).setPendingApproval(41L, "APR-10009");
        verify(taskService).transition(task, TaskStatus.WAITING_APPROVAL);
        // 挂起不是失败：不计失败、不广播
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        verify(events, never()).publishEvent(any());
    }

    @Test
    @DisplayName("挂起写不进库时如实判失败，不装作挂好了")
    void suspendFailureFailsTask() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        HubTask task = waitingTask(null);
        task.setStatus(TaskStatus.RUNNING);
        TaskStep step = new TaskStep();
        step.setId(7L);
        step.setSeq(1);
        when(taskMapper.setPendingApproval(41L, "APR-10009"))
                .thenThrow(new RuntimeException("库断了"));
        // failTask 里会重新读一次
        when(taskMapper.selectById(41L)).thenReturn(task);

        ReflectionTestUtils.invokeMethod(d, "suspendForApproval", task, step, "APR-10009");

        // 失败原因必须写明是"写挂起状态失败"，否则页面上只看到一句泛泛的失败，
        // 谁也想不到根因是审批单没落库
        verify(taskService, org.mockito.Mockito.atLeastOnce())
                .log(eq(41L), anyString(), anyString(), argThatContains("写入挂起状态失败"));
    }

    // ---------- 扫描 ----------

    @Test
    @DisplayName("没有在等审批的任务时一次都不查审批单")
    void sweepWithoutWaitingDoesNothing() {
        ApprovalDesk desk = mock(ApprovalDesk.class);
        TaskDispatcher d = dispatcher(desk);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of());

        int handled = d.sweepApprovals();

        assert handled == 0;
        verify(desk, never()).statusOf(anyString());
    }

    @Test
    @DisplayName("查不到审批单状态时继续等，既不通过也不驳回")
    void unknownStatusKeepsWaiting() {
        ApprovalDesk desk = mock(ApprovalDesk.class);
        TaskDispatcher d = dispatcher(desk);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(waitingTask("APR-10009")));
        when(desk.statusOf("APR-10009")).thenReturn(null);

        int handled = d.sweepApprovals();

        // 查库抖动一次就把用户正在等的事判了，比多等 10 秒糟得多
        assert handled == 0;
        verify(taskService, never()).transition(any(), anyString());
    }

    @Test
    @DisplayName("还在 PENDING 的单不推动任务")
    void pendingApprovalKeepsWaiting() {
        ApprovalDesk desk = mock(ApprovalDesk.class);
        TaskDispatcher d = dispatcher(desk);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(waitingTask("APR-10009")));
        when(desk.statusOf("APR-10009")).thenReturn("PENDING");

        int handled = d.sweepApprovals();

        assert handled == 0;
        verify(taskService, never()).transition(any(), anyString());
    }

    @Test
    @DisplayName("没有审批桌实现时一条都不处理，也不抛")
    void missingDeskIsSafe() {
        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper, agentMapper,
                runMapper, executionService, taskService, projectMapper, events, null, null);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(waitingTask("APR-10009")));

        assert d.sweepApprovals() == 0;
        verify(taskService, never()).transition(any(), anyString());
    }

    @Test
    @DisplayName("扫描时库报错只记日志，不把异常抛给定时任务框架")
    void dbFailureDoesNotKillScheduler() {
        TaskDispatcher d = dispatcher(mock(ApprovalDesk.class));
        when(taskMapper.selectAwaitingApproval()).thenThrow(new RuntimeException("connection reset"));

        assert d.sweepApprovals() == 0;
    }

    // ---------- 决定 ----------

    @Test
    @DisplayName("批准后清掉单号并重新入队")
    void approvedRequeuesTask() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        HubTask t = waitingTask("APR-10009");
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(t));
        when(taskMapper.selectById(41L)).thenReturn(t);

        d.onApprovalDecided("APR-10009", "APPROVED");

        verify(taskMapper).setPendingApproval(41L, null);
        verify(taskService).transition(t, TaskStatus.QUEUED);
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
    }

    @Test
    @DisplayName("驳回时任务失败，原因里带「审批被驳回」好让自动重试放弃")
    void rejectedFailsTask() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        HubTask t = waitingTask("APR-10009");
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(t));
        when(taskMapper.selectById(41L)).thenReturn(t);

        d.onApprovalDecided("APR-10009", "REJECTED");

        verify(taskMapper).setPendingApproval(41L, null);
        verify(taskMapper).transition(41L, TaskStatus.WAITING_APPROVAL, TaskStatus.FAILED);
        // AutoRetryPolicy 靠这几个字判断"重跑没用"，少了它就会每几分钟重弹一次审批
        verify(taskService).log(eq(41L), anyString(), anyString(),
                argThatContains("审批被驳回"));
    }

    @Test
    @DisplayName("过期时任务转暂停而不是失败 —— 活还在，点继续就能接着跑")
    void expiredPausesTask() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        HubTask t = waitingTask("APR-10009");
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(t));
        when(taskMapper.selectById(41L)).thenReturn(t);

        d.onApprovalDecided("APR-10009", "EXPIRED");

        // 过期不等于失败。库里 19 张单里 11 张是过期：审批默认 30 分钟失效，
        // 半夜跑的任务几乎必然过期，于是"没人及时点一下"被记成了"任务失败" ——
        // 而里面的改动、已完成的步骤、待确认的成果明明都还在。
        // 所以这里钉的是 PAUSED，并且明确不许落到 FAILED。
        verify(taskService).transition(t, TaskStatus.PAUSED);
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        verify(taskService).log(eq(41L), anyString(), anyString(),
                argThatContains("已过期"));
    }

    @Test
    @DisplayName("单号对不上任何任务时什么都不做")
    void unknownApprovalNoIsIgnored() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of(waitingTask("APR-10009")));

        d.onApprovalDecided("APR-99999", "APPROVED");

        verify(taskMapper, never()).setPendingApproval(anyLong(), any());
        verify(taskService, never()).transition(any(), anyString());
    }

    @Test
    @DisplayName("已经没有人等这张单了也不抛")
    void noWaitingTasksIsSafe() {
        TaskDispatcher d = dispatcher(ApprovalDesk.NONE);
        when(taskMapper.selectAwaitingApproval()).thenReturn(List.of());

        d.onApprovalDecided("APR-10009", "APPROVED");

        verify(taskMapper, never()).setPendingApproval(anyLong(), any());
    }

    /** Mockito 的 contains 匹配器写起来啰嗦，包一层让断言意图直接写在调用处。 */
    private static String argThatContains(String needle) {
        return org.mockito.ArgumentMatchers.argThat(s -> s != null && s.contains(needle));
    }
}
