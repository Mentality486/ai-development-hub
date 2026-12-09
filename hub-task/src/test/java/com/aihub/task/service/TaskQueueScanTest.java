package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调度器一次看一批排队任务，而不是只盯队头那一条。
 *
 * <p><b>为什么要改</b>（实测踩到）：原来 {@code poll()} 调 {@code selectNextQueued()}
 * 只取一条，取到之后发现主 Agent 正忙就退回队列，5 秒后下一轮再取 —— 又是它。
 * 于是队头那条只要卡在一个满载的 Agent 上，后面所有任务全部饿死，
 * 而症状看起来像"系统卡了"：队列里明明有活，谁都不动。
 *
 * <p><b>另一个洞</b>：工作线程池原来是 {@code newCachedThreadPool()}（无界）。
 * 一次灌进 20 条任务就是 20 个线程、20 条 ACP 会话、20 份 mvn 编译同时开跑。
 * 现在改成有界池，满了就留到下一轮。
 *
 * <p>这两条都在这里钉住：<b>跑不了的那条不许挡住后面的</b>，
 * <b>池满的那条留在队列里、不许凭空标失败</b>。
 */
class TaskQueueScanTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final TaskService taskService = mock(TaskService.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);

    private TaskDispatcher dispatcher(int maxWorkers) {
        TaskDispatcher d = new TaskDispatcher(
                taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                agentMapper,
                mock(AgentRunMapper.class),
                executionService,
                taskService,
                mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class),
                null,
                null);
        ReflectionTestUtils.setField(d, "enabled", true);
        ReflectionTestUtils.setField(d, "maxWorkers", maxWorkers);
        return d;
    }

    private HubTask queued(long id, long agentId) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo("TASK-9" + id);
        t.setStatus(TaskStatus.QUEUED);
        t.setPrimaryAgentId(agentId);
        t.setTaskType("CODE_CHANGE");
        t.setRawRequirement("随便改点什么");
        return t;
    }

    private AgentRegistry agent(String status) {
        AgentRegistry a = new AgentRegistry();
        a.setId(1L);
        a.setAgentKey("claude-code");
        a.setDisplayName("Claude Code");
        a.setStatus(status);
        return a;
    }

    private AgentRegistry agent(String status, long id, int max, int current) {
        AgentRegistry a = agent(status);
        a.setId(id);
        a.setMaxConcurrency(max);
        a.setCurrentSessions(current);
        return a;
    }

    @Test
    @DisplayName("同一个 Agent 只有一格容量时，一轮里只派一条给它")
    void oneSlotAgentGetsOneTaskPerRound() throws Exception {
        TaskDispatcher d = dispatcher(8);
        HubTask a1 = queued(21L, 1L);
        HubTask a2 = queued(22L, 1L);   // 同一个 Agent
        when(taskMapper.selectQueuedBatch(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(a1, a2));
        // 数据库说这个 Agent 还没开跑（currentSessions=0），容量只有 1。
        // 不做本地预占的话，两条都会被放行 —— 第二条一定会撞上 AGENT_BUSY 退回队列，
        // 5 秒后再来一遍，队列看起来在空转。
        when(agentMapper.selectById(1L)).thenReturn(agent(AgentStatus.ONLINE, 1L, 1, 0));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        List<Long> started = Collections.synchronizedList(new ArrayList<>());
        when(taskMapper.selectById(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(inv -> {
            started.add(inv.getArgument(0));
            entered.countDown();
            hold.await(5, TimeUnit.SECONDS);
            return null;
        });

        try {
            d.poll();
            assertTrue(entered.await(5, TimeUnit.SECONDS), "第一条应该已经开跑");
            Thread.sleep(300);
            assertEquals(1, started.size(), "一格容量的 Agent 一轮只该接一条，实际：" + started);
        } finally {
            hold.countDown();
        }
    }

    @Test
    @DisplayName("Agent 还有空位时，后面的任务不会被前面那条挡住")
    void spareCapacityStillDispatches() throws Exception {
        TaskDispatcher d = dispatcher(8);
        HubTask a1 = queued(31L, 1L);
        HubTask a2 = queued(32L, 1L);
        when(taskMapper.selectQueuedBatch(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(a1, a2));
        // 两格容量、当前 1 个忙：还剩一格，第二条第也该能派出去
        when(agentMapper.selectById(1L)).thenReturn(agent(AgentStatus.ONLINE, 1L, 2, 1));

        CountDownLatch both = new CountDownLatch(2);
        CountDownLatch hold = new CountDownLatch(1);
        when(taskMapper.selectById(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(inv -> {
            both.countDown();
            hold.await(5, TimeUnit.SECONDS);
            return null;
        });

        try {
            d.poll();
            assertTrue(both.await(5, TimeUnit.SECONDS),
                    "两格容量还剩一格时，两条都该被派出去（否则上限被悄悄砍成 1）");
        } finally {
            hold.countDown();
        }
    }

    @Test
    @DisplayName("队头那条的 Agent 正忙时，后面的任务照样能被领走")
    void busyHeadDoesNotStarveTheQueue() {
        TaskDispatcher d = dispatcher(8);
        HubTask head = queued(1L, 1L);      // 卡在满载的 Agent 上
        HubTask behind = queued(2L, 2L);    // 排在它后面，Agent 有空
        when(taskMapper.selectQueuedBatch(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(head, behind));
        when(agentMapper.selectById(1L)).thenReturn(agent(AgentStatus.BUSY));
        when(agentMapper.selectById(2L)).thenReturn(agent(AgentStatus.ONLINE));
        // runTask 第一件事就是按 id 重读任务；返回 null 让它干净地退出，
        // 这条用例只关心"谁被提交进了执行流程"。
        when(taskMapper.selectById(org.mockito.ArgumentMatchers.anyLong())).thenReturn(null);

        d.poll();

        // 队头那条压根不该进 runTask
        verify(taskMapper, never()).selectById(1L);
        // 后面那条必须进去了 —— 这就是修好之前拿不到的行为
        verify(taskMapper, timeout(3000).atLeastOnce()).selectById(2L);
        // 跑不了的这条也不能被标失败或改状态，它只是"这一轮不派"
        verify(taskMapper, never()).transition(any(), any(), anyString());
    }

    @Test
    @DisplayName("工作线程池满了，多出来的任务留在队列里，不丢也不标失败")
    void boundedPoolLeavesTheRestQueued() throws Exception {
        TaskDispatcher d = dispatcher(1);   // 只允许一个任务同时跑
        List<HubTask> batch = new ArrayList<>();
        for (long id = 11; id <= 13; id++) {
            batch.add(queued(id, 1L));
        }
        when(taskMapper.selectQueuedBatch(org.mockito.ArgumentMatchers.anyInt())).thenReturn(batch);
        when(agentMapper.selectById(1L)).thenReturn(agent(AgentStatus.ONLINE));

        // 第一个任务一旦进 runTask 就卡住，把唯一的工作线程占死
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        List<Long> started = Collections.synchronizedList(new ArrayList<>());
        when(taskMapper.selectById(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(inv -> {
            started.add(inv.getArgument(0));
            entered.countDown();
            hold.await(5, TimeUnit.SECONDS);
            return null;   // 放行之后 runTask 直接退出，不做别的
        });

        try {
            d.poll();
            // 确认唯一那个线程真的进去了（不然"只有一条开跑"可能只是还没轮到它）
            assertTrue(entered.await(5, TimeUnit.SECONDS), "第一个任务应该已经开跑");
            // 给被拒的两条一点时间：如果实现是错的（无界池），它们会在这段时间里进来
            Thread.sleep(300);
            assertEquals(1, started.size(), "有界池只该放一个任务进去，实际开跑：" + started);
            // 池满不是失败：不许把任何一条标成 FAILED
            verify(taskMapper, never()).transition(any(), any(), anyString());
        } finally {
            hold.countDown();
        }
    }
}
