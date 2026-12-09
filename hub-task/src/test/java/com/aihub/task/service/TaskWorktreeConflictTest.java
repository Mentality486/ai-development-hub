package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.mapper.AgentSessionMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
 * M4：一个工作区里住两个任务的时候，必须当场说清楚，而不是闷头跑。
 *
 * <p>实测背景（不是推测）：{@code hub_task.worktree_path} 上没有唯一约束，建任务时
 * 调用方显式传的 {@code cwd} 又是原样采用的，于是 TASK-10015/10016/10017 三单
 * 落在同一个 {@code worktrees/TASK-RETRYDEMO} 里。第一个跑失败的 Agent 留下一个
 * 编译不过的 {@code Broken.java}，后面两个一出门就判"编译验收未通过"，
 * 而它们的需求原文是「只回复 OK 两个字，不要修改任何文件」。
 *
 * <p>这里钉两件事：①新建任务时拦住；②老数据在调度时也要拦住，且原因要写成人话。
 */
class TaskWorktreeConflictTest {

    private static final String CWD = "/home/wangchong/ai-hub/worktrees/TASK-RETRYDEMO";

    private static HubTask task(long id, String no, String status, String cwd) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setTitle("t");
        t.setRawRequirement("只回复 OK 两个字，不要修改任何文件");
        t.setStatus(status);
        t.setWorktreePath(cwd);
        t.setPriority(50);
        t.setRetryCount(0);
        t.setMaxRetry(2);
        return t;
    }

    private static TaskService service(HubTaskMapper taskMapper) {
        return new TaskService(taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class),
                null, null);
    }

    @Test
    void createRefusesAWorktreeSomebodyElseIsStillUsing() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        HubTask holder = task(15, "TASK-10015", TaskStatus.FAILED, CWD);
        when(taskMapper.selectHoldingWorktree(CWD, null, false)).thenReturn(List.of(holder));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service(taskMapper).requireWorktreeFree(CWD, null, false));

        // 只说"工作区被占用"没用 —— 用户得知道是谁占着、下一步该干嘛
        String msg = e.getMessage();
        assertTrue(msg.contains("TASK-10015"), msg);
        assertTrue(msg.contains("失败"), msg);
        assertTrue(msg.contains("不传 cwd"), msg);
    }

    /**
     * 重试只看"还有没有活着的人占着"，建新任务才连已成活的半成品一起算。
     *
     * <p>这条钉的是口径，不是实现细节：TASK-10015/10016/10017 三个都失败了、都指着
     * 同一个 {@code TASK-RETRYDEMO}。如果重试也把"另一个失败任务指着这里"算成占用，
     * 这三个会互相锁死 —— A 说 B 占着、B 说 C 占着、C 说 A 占着，谁都没法重试。
     * 一个用户完全没有出口的死锁，比原来那个 bug 更难受。
     */
    @Test
    void retryOnlyCountsLiveTasksSoFailedSiblingsDoNotDeadlock() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        HubTask failed = task(15, "TASK-10015", TaskStatus.FAILED, CWD);
        when(taskMapper.selectByNo("TASK-10015")).thenReturn(failed);
        when(taskMapper.selectHoldingWorktree(CWD, 15L, true)).thenReturn(List.of());
        // 状态机那一步要放行，否则断言的是"transition 抛错"而不是"占用检查没拦"
        when(taskMapper.transition(anyLong(), anyString(), anyString())).thenReturn(1);

        assertDoesNotThrow(() -> service(taskMapper).retry("TASK-10015"));
        // 重试：只算活着的
        verify(taskMapper).selectHoldingWorktree(CWD, 15L, true);
    }

    @Test
    void newTaskCountsEverythingStillSittingThere() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        when(taskMapper.selectHoldingWorktree(CWD, null, false))
                .thenReturn(List.of(task(15, "TASK-10015", TaskStatus.FAILED, CWD)));

        TaskService.CreateRequest req = new TaskService.CreateRequest(
                "只回复 OK", "只回复 OK 两个字，不要修改任何文件",
                null, null, null, CWD, null, null, null);
        assertThrows(BusinessException.class, () -> service(taskMapper).create(req));
        // 建新任务：连已结束的半成品也算占用
        verify(taskMapper).selectHoldingWorktree(CWD, null, false);
    }

    @Test
    void freeWorktreePasses() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        when(taskMapper.selectHoldingWorktree(CWD, null, false)).thenReturn(List.of());
        assertDoesNotThrow(() -> service(taskMapper).requireWorktreeFree(CWD, null, false));
    }

    /**
     * 建单入口必须真的走到这个检查，而不是只在别处写了一个没人调的方法。
     *
     * <p>这条是补上的：第一版只测了 {@code requireWorktreeFree} 自己，
     * 把 {@code create} 里那行调用注释掉，六条用例全绿 —— 检查写好了但没接上，
     * 这种"看起来修了"的状态比没修更糟。
     */
    @Test
    void createActuallyCallsTheCheck() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        when(taskMapper.selectHoldingWorktree(CWD, null, false))
                .thenReturn(List.of(task(15, "TASK-10015", TaskStatus.FAILED, CWD)));

        TaskService.CreateRequest req = new TaskService.CreateRequest(
                "只回复 OK", "只回复 OK 两个字，不要修改任何文件",
                null, null, null, CWD, null, null, null);

        BusinessException e = assertThrows(BusinessException.class, () -> service(taskMapper).create(req));
        assertTrue(e.getMessage().contains("TASK-10015"), e.getMessage());
        // 拦在建单阶段 = 一行都不该写进库
        verify(taskMapper, never()).insert(any(HubTask.class));
    }

    @Test
    void blankCwdNeedsNoCheck() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        assertDoesNotThrow(() -> service(taskMapper).requireWorktreeFree("  ", null, false));
        assertDoesNotThrow(() -> service(taskMapper).requireWorktreeFree(null, null, false));
        verify(taskMapper, never()).selectHoldingWorktree(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    /**
     * 查询本身失败时不能把用户挡在门外。
     *
     * <p>这是个防踩踏的检查，不是安全边界：漏挡一次只是多跑一个可能踩到别人的任务，
     * 挡错一次是用户明明没做错却被拒绝派活。
     */
    @Test
    void lookupFailureDoesNotBlockTheUser() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        when(taskMapper.selectHoldingWorktree(anyString(), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenThrow(new RuntimeException("db down"));
        assertDoesNotThrow(() -> service(taskMapper).requireWorktreeFree(CWD, null, false));
    }

    /**
     * 重试必须先查占用再动重试次数。
     *
     * <p>反过来的话，检查没过时 {@code retry_count} 已经加了，
     * 用户把占用处理掉再点一次，会看到"第 2 次尝试"却一次都没真的跑过。
     */
    @Test
    void retryChecksTheWorktreeBeforeBurningARetry() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        HubTask failed = task(15, "TASK-10015", TaskStatus.FAILED, CWD);
        when(taskMapper.selectByNo("TASK-10015")).thenReturn(failed);
        when(taskMapper.selectHoldingWorktree(CWD, 15L, true)).thenReturn(List.of(task(16, "TASK-10016", TaskStatus.FAILED, CWD)));

        TaskService svc = service(taskMapper);
        assertThrows(BusinessException.class, () -> svc.retry("TASK-10015"));
        verify(taskMapper, never()).bumpRetry(anyLong());
    }

    /**
     * 老数据进到执行期也要拦：这类任务绕过建单检查进来的，库里已经躺着了。
     */
    @Test
    void dispatcherFailsTheTaskInsteadOfRunningInSomeonesDirtyWorktree() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        TaskStepMapper stepMapper = mock(TaskStepMapper.class);
        TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
        AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentExecutionService executionService = mock(AgentExecutionService.class);

        HubTask queued = task(17, "TASK-10017", TaskStatus.QUEUED, CWD);
        queued.setPrimaryAgentId(3L);
        when(taskMapper.selectById(17L)).thenReturn(queued);
        when(taskMapper.selectHoldingWorktree(CWD, 17L, true))
                .thenReturn(List.of(task(15, "TASK-10015", TaskStatus.FAILED, CWD),
                        task(16, "TASK-10016", TaskStatus.FAILED, CWD)));
        AgentRegistry agent = new AgentRegistry();
        agent.setId(3L);
        agent.setAgentKey("codex");
        agent.setDisplayName("Codex CLI");
        agent.setStatus(AgentStatus.ONLINE);
        when(agentMapper.selectById(3L)).thenReturn(agent);
        when(taskAgentMapper.selectByTask(anyLong())).thenReturn(List.of());

        TaskService taskService = new TaskService(taskMapper, stepMapper, taskAgentMapper,
                mock(TaskLogMapper.class), agentMapper, mock(AgentCapabilityMapper.class),
                executionService, null, null);
        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper, agentMapper,
                runMapper, executionService, taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
        ReflectionTestUtils.setField(d, "enabled", true);

        ReflectionTestUtils.invokeMethod(d, "runTask", queued);

        // 绝不能在这个目录里开会话
        verify(executionService, never()).createSession(anyString(), anyString(), anyString());
        // 也绝不能把它标成 RUNNING 之后不管
        verify(taskMapper, never()).transition(eq(17L), anyString(), eq(TaskStatus.RUNNING));

        ArgumentCaptor<HubTask> saved = ArgumentCaptor.forClass(HubTask.class);
        verify(taskMapper, org.mockito.Mockito.atLeastOnce()).updateById(saved.capture());
        String all = saved.getAllValues().stream()
                .map(HubTask::getErrorMessage).filter(java.util.Objects::nonNull)
                .reduce("", (a, b) -> a + b);
        assertTrue(all.contains("TASK-10015"), all);
        assertTrue(all.contains("工作目录"), all);
        // 两个占用者都要说到，别只报一个让人以为处理完一个就没事了
        assertTrue(all.contains("1 个任务也在这个目录里"), all);
        // 状态要靠 transition 真的落到 FAILED，而不是靠内存对象自己变 ——
        // transition 是条件 UPDATE（status = 期望值），断言它的三个参数才钉得住。
        verify(taskMapper).transition(17L, TaskStatus.QUEUED, TaskStatus.FAILED);
    }
}
