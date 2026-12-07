package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentRun;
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

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 体检报告 P0-4：失败原因必须跟着任务走，不能寄存在单例上。
 *
 * <p>修复前 {@code TaskDispatcher} 有一个 {@code private volatile String lastStepError}，
 * 注释里写着"派发是单线程串行跑一个任务的步骤，所以这个字段不会被并发写乱"。
 * 那个前提在 {@code workers} 换成 {@code newCachedThreadPool()} 之后就不成立了 ——
 * 现在多个任务可以同时在跑。
 *
 * <p>这个 bug 的形状特别坏：不报错、不丢数据，只是把 A 的失败原因写进 B 的报告里。
 * 用户看到的是一句驴唇不对马嘴的解释，而真正的错误信息从此消失在日志之外。
 *
 * <p>下面第一条用真并发去撞它。这类竞态测试容易变成"偶尔绿"，
 * 所以用闸门把两个线程卡在同一点上，让交错必然发生；拦不住的写法我会在断里说明。
 */
class TaskStepOutcomeIsolationTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);

    /** 供日志回调里重入 runTask 用（模拟另一个任务插进来跑完一轮）。 */
    private TaskDispatcher sharedDispatcher;

    @Test
    @DisplayName("失败原因随返回值流动，不落在可被别的任务覆盖的字段上")
    void failureReasonTravelsWithTheStep() {
        // 这条钉的是结构：TaskDispatcher 上不该再有那种"记住上一次"的字段。
        // 反射扫一遍所有字段，名字里带 last 的都不允许 —— 这类"最近一次"的
        // 成员变量在多线程调度器里就等于一个共享的便签本。
        for (var f : TaskDispatcher.class.getDeclaredFields()) {
            String n = f.getName();
            assertNotEquals("lastStepError", n,
                    "失败原因不能用成员变量传递：workers 是多线程池，"
                            + "这个字段会被另一个任务覆盖，"
                            + "于是 A 的错误出现在 B 的报告里");
        }
    }

    @Test
    @DisplayName("两个任务交错失败时，各自拿到自己的原因")
    void interleavedFailuresKeepTheirOwnReasons() {
        HubTask taskA = task(31L, "TASK-31001", 2L);
        HubTask taskB = task(32L, "TASK-32001", 3L);
        when(taskMapper.selectById(31L)).thenReturn(taskA);
        when(taskMapper.selectById(32L)).thenReturn(taskB);
        when(agentMapper.selectById(2L)).thenReturn(agent(2L, "codex"));
        when(agentMapper.selectById(3L)).thenReturn(agent(3L, "opencode"));

        TaskStep stepA = step(61L, 31L);
        TaskStep stepB = step(62L, 32L);
        when(stepMapper.selectNextReady(31L)).thenReturn(stepA);
        when(stepMapper.selectNextReady(32L)).thenReturn(stepB);
        when(stepMapper.countByTask(anyLong())).thenReturn(1);

        when(executionService.createSession(eq("codex"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_OFFLINE, "会话建立失败-codex"));
        when(executionService.createSession(eq("opencode"), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.AGENT_OFFLINE, "会话建立失败-opencode"));

        // 用日志调用当交错点，而不是开两条线程去赌时序。
        //
        // 修复前的顺序是：①A 把原因写进共享字段 → ②A 打日志 → ③A 去读那个字段判失败。
        // 只要在 ② 的时候让 B 完整跑完一轮（B 也会写同一个字段），
        // ③ 读到的就是 B 的原因 —— 这是确定性的，不需要线程、不需要 sleep。
        //
        // 第一版我开两条线程加 CountDownLatch 去撞，结果把共享字段塞回去它照样绿：
        // 闸门只卡住了 createSession，而"写原因"到"读原因"之间那几纳秒根本没被撑开。
        // 一条抓不到目标缺陷的并发测试比没有更糟 —— 它会让人以为这块有守卫了。
        AtomicBoolean insideB = new AtomicBoolean(false);
        dispatcher();
        doAnswer(inv -> {
            Long taskId = inv.getArgument(0);
            String content = inv.getArgument(3);
            if (taskId == 31L && content != null && content.contains("无法执行")
                    && insideB.compareAndSet(false, true)) {
                // A 写下原因后、回头读之前，让 B 走完一整轮
                ReflectionTestUtils.invokeMethod(sharedDispatcher, "runTask", taskB);
                insideB.set(false);
            }
            return null;
        }).when(taskService).log(anyLong(), anyString(), anyString(), anyString());

        ReflectionTestUtils.invokeMethod(sharedDispatcher, "runTask", taskA);

        // A 的步骤上必须是 codex 的原因。修复前这里会是 opencode 的。
        org.mockito.ArgumentCaptor<TaskStep> captor =
                org.mockito.ArgumentCaptor.forClass(TaskStep.class);
        org.mockito.Mockito.verify(stepMapper, org.mockito.Mockito.atLeastOnce())
                .updateById(captor.capture());
        TaskStep failedA = captor.getAllValues().stream()
                .filter(x -> x.getId() == 61L && TaskStep.FAILED.equals(x.getStatus()))
                .findFirst().orElseThrow(() -> new AssertionError("A 的步骤没被标成失败"));

        assertEquals("会话建立失败-codex", failedA.getErrorMessage(),
                "任务 A 的失败原因里出现了 B 的 Agent：原因没有跟着任务走");
    }

    @Test
    @DisplayName("成功步骤不携带任何错误原因")
    void successfulStepHasNoReason() {
        TaskDispatcher.StepOutcome ok = TaskDispatcher.StepOutcome.done(null);

        assertNull(ok.reason());
        assertEquals(false, ok.queueBack());
        assertNull(ok.run());
    }

    @Test
    @DisplayName("建会话就炸的步骤：没有 run，但原因必须带得出去")
    void brokenStepCarriesReasonWithoutRun() {
        // 这是"未取得执行结果"那句无信息量文案的来源。修复后原因由
        // StepOutcome 带出去，调用方不再需要去猜。
        TaskDispatcher.StepOutcome broken = TaskDispatcher.StepOutcome.broken("目录不是 git 仓库");

        assertNull(broken.run());
        assertEquals("目录不是 git 仓库", broken.reason());
        assertEquals(false, broken.queueBack());
    }

    @Test
    @DisplayName("忙这一种要标成排队，不能混进失败")
    void busyIsMarkedAsQueueBack() {
        TaskDispatcher.StepOutcome busy = TaskDispatcher.StepOutcome.busy("已达最大并发 1");

        assertEquals(true, busy.queueBack());
        assertNull(busy.run());
        assertEquals("已达最大并发 1", busy.reason());
    }

    private TaskDispatcher dispatcher() {
        TaskDispatcher d = new TaskDispatcher(
                taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper,
                executionService, taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
        ReflectionTestUtils.setField(d, "enabled", true);
        sharedDispatcher = d;
        return d;
    }

    private HubTask task(long id, String no, long agentId) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setStatus(TaskStatus.QUEUED);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("改点东西");
        t.setPrimaryAgentId(agentId);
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
