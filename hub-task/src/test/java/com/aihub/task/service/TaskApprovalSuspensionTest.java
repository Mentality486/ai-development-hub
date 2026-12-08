package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.entity.AgentStatus;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 出现挂起审批单时，这一步就不能算做完 —— 不管 run 记的是什么状态。
 *
 * <p>钉的是 TASK-10131 那个缺陷：Agent 要做 {@code git push}，审批门回了 cancelled，
 * 但它没停，绕开这条命令把别的活干完了，run 记成 <b>SUCCESS</b>。
 * 而当时的挂起检查写在"run 不是成功"的那个分支里，成功分支先 return 就把它跳过了。
 *
 * <p>后果是三重失效，而且是静默的：
 * <ol>
 *   <li>任务照常走到 SUCCESS，没人知道有一步其实被拦住了；</li>
 *   <li>那张 push 单在任务收尾时被作废，理由是"任务成功，不用再批了"；</li>
 *   <li>于是"批准了也执行不了、不批准也没发生"—— 审批门看着在，实际谁都没拦。</li>
 * </ol>
 *
 * <p>所以这里的断言不是"某个方法被调了"，而是<b>顺序</b>：
 * 只要这一轮产生过挂起单，无论 run 说什么，都必须走挂起而不是成功。
 */
class TaskApprovalSuspensionTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);

    @SuppressWarnings("unchecked")
    private ObjectProvider<ApprovalDesk> desks() {
        ObjectProvider<ApprovalDesk> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(ApprovalDesk.NONE);
        return p;
    }

    private TaskDispatcher dispatcher() {
        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper, agentMapper,
                runMapper, executionService, taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null, desks());
        ReflectionTestUtils.setField(d, "enabled", true);
        ReflectionTestUtils.setField(d, "stepTimeoutMs", 200L);
        return d;
    }

    private HubTask task() {
        HubTask t = new HubTask();
        t.setId(71L);
        t.setTaskNo("TASK-71001");
        t.setTitle("加一行说明");
        t.setStatus(TaskStatus.QUEUED);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("改点东西");
        t.setPrimaryAgentId(2L);
        t.setWorktreePath("/tmp/wt/task-71001");
        return t;
    }

    private AgentRegistry agent() {
        AgentRegistry a = new AgentRegistry();
        a.setId(2L);
        a.setAgentKey("claude-code");
        a.setDisplayName("Claude Code");
        a.setStatus(AgentStatus.ONLINE);
        a.setEnabled(true);
        a.setMaxConcurrency(1);
        return a;
    }

    private TaskStep step() {
        TaskStep s = new TaskStep();
        s.setId(91L);
        s.setTaskId(71L);
        s.setSeq(1);
        s.setTitle("实现");
        s.setDescription("实现需求");
        s.setStatus(TaskStep.PENDING);
        return s;
    }

    private AgentRun run(String status) {
        AgentRun r = new AgentRun();
        r.setId(301L);
        r.setRunNo("RUN-301");
        r.setStatus(status);
        return r;
    }

    private void stubRun(AgentRun ended) {
        when(taskMapper.selectById(71L)).thenReturn(task());
        when(agentMapper.selectById(2L)).thenReturn(agent());
        // 只给一个步骤，第二次返回 null —— 否则 mock 会一直吐同一步，
        // runTask 的 while(true) 就会空转到堆爆掉（第一版就是这么挂的）。
        when(stepMapper.selectNextReady(71L)).thenReturn(step(), null);
        when(stepMapper.countByTask(71L)).thenReturn(1);
        when(taskAgentMapper.selectByTask(71L)).thenReturn(java.util.List.of());

        AgentSession session = new AgentSession();
        session.setId(11L);
        session.setSessionKey("sess-11");
        session.setAcpSessionId("acp-11");
        when(executionService.createSession(eq("claude-code"), anyString(), anyString()))
                .thenReturn(session);

        when(executionService.startRun(anyString(), anyString(), eq(71L), eq("TASK-71001")))
                .thenReturn(run(AgentRun.STATUS_RUNNING));
        // awaitRun 靠 runMapper 轮询，第一次就返回终态
        when(runMapper.selectById(301L)).thenReturn(ended);
    }

    @Test
    @DisplayName("run 记为 SUCCESS 但产生了挂起单：必须挂起，不许判成功")
    void successRunWithPendingApprovalSuspends() {
        stubRun(run(AgentRun.STATUS_SUCCESS));
        when(executionService.pendingApprovalOf(301L)).thenReturn("APR-10020");

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task());

        // 这是这条用例的全部意义：run 说成功了，但有一张单在等人。
        verify(taskMapper).setPendingApproval(71L, "APR-10020");
        verify(taskService).transition(any(HubTask.class), eq(TaskStatus.WAITING_APPROVAL));
        // 绝不许判失败，也绝不许验收 —— 验收会把那张单作废掉
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.VERIFYING));
    }

    @Test
    @DisplayName("run 记为 CANCELLED 且有挂起单：挂起而不是失败")
    void cancelledRunWithPendingApprovalSuspends() {
        stubRun(run(AgentRun.STATUS_CANCELLED));
        when(executionService.pendingApprovalOf(301L)).thenReturn("APR-10021");

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task());

        verify(taskMapper).setPendingApproval(71L, "APR-10021");
        verify(taskService).transition(any(HubTask.class), eq(TaskStatus.WAITING_APPROVAL));
        verify(taskMapper, never()).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
    }

    @Test
    @DisplayName("没有挂起单时，成功的 run 照旧走成功")
    void cleanSuccessStillSucceeds() {
        stubRun(run(AgentRun.STATUS_SUCCESS));
        when(executionService.pendingApprovalOf(301L)).thenReturn(null);

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task());

        // 别为了修挂起把正常路径也挂住了
        verify(taskMapper, never()).setPendingApproval(anyLong(), any());
        verify(taskService, never()).transition(any(), eq(TaskStatus.WAITING_APPROVAL));
    }

    @Test
    @DisplayName("没有挂起单的失败仍然是失败")
    void cleanFailureStillFails() {
        stubRun(run(AgentRun.STATUS_FAILED));
        when(executionService.pendingApprovalOf(301L)).thenReturn(null);

        ReflectionTestUtils.invokeMethod(dispatcher(), "runTask", task());

        verify(taskMapper).transition(anyLong(), anyString(), eq(TaskStatus.FAILED));
        verify(taskMapper, never()).setPendingApproval(anyLong(), any());
    }
}
