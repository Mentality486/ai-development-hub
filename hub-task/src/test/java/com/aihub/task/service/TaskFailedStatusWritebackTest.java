package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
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
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * failTask 把任务标成 FAILED 之后，不能让内存里的旧状态再写回库里。
 *
 * <p>现场（TASK-10137，M4 实测时撞出来的）：任务因为「工作目录还被别人占着」判了失败，
 * 日志一条条刷着「任务失败：…」，数据库里 {@code status} 却是 {@code QUEUED}、
 * {@code finished_at} 还有值。12 秒内日志从 170 条涨到 185 条 —— 调度器每 5 秒把它领出来
 * 再失败一次，永远停不下来，用户看到的是一个"永远在排队、永远失败"的鬼任务。
 *
 * <p>病根是一次前后不一致：{@code taskMapper.transition(id, from, to)} 是直接打库的条件
 * UPDATE，<b>不回写实体</b>，所以那一行跑完之后 {@code fresh.getStatus()} 还是 QUEUED；
 * 紧接着的 {@code updateById(fresh)}（失败路径抓交付物之后补的那次落库）就把 QUEUED
 * 原样写回去了，把刚置的 FAILED 抹得干干净净。
 *
 * <p>这个用例钉的不是"抓没抓交付物"，而是<b>最后一次落库写进去的状态是什么</b> ——
 * 前者已被 {@code TaskFailedDeliveryTest} 覆盖，但恰恰是因为那次修复新加了一次
 * {@code updateById}，才把这个更早就埋着的隐患激活了。
 */
class TaskFailedStatusWritebackTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskStepMapper stepMapper = mock(TaskStepMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentExecutionService executionService = mock(AgentExecutionService.class);
    private final TaskService taskService = mock(TaskService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final TaskDeliveryService deliveryService = mock(TaskDeliveryService.class);

    /**
     * 造一个「进 failTask 时还是 QUEUED」的任务 —— 这正是死循环现场的形状：
     * 上一轮失败把它写回了 QUEUED，这一轮又被领出来。
     */
    private TaskDispatcher dispatcherFor(HubTask fresh) throws Exception {
        when(taskMapper.selectById(fresh.getId())).thenReturn(fresh);
        when(taskAgentMapper.selectByTask(fresh.getId())).thenReturn(List.of());
        AgentRegistry agent = new AgentRegistry();
        agent.setId(7L);
        agent.setAgentKey("claude-code");
        when(agentMapper.selectById(7L)).thenReturn(agent);

        when(deliveryService.collect(any(), any())).thenReturn(
                new TaskDeliveryService.Changes("M\tA.java", "diff", false, 3, 1, null));
        when(deliveryService.commitsSince(any(), any())).thenReturn(List.of());
        when(deliveryService.allowLocalCommit(anyLong())).thenReturn(true);
        when(deliveryService.commitLocally(any(), anyString())).thenReturn(
                new TaskDeliveryService.Commit("abc1234def", "msg"));

        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<TaskDeliveryService> deliveryProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(deliveryProvider.getIfAvailable()).thenReturn(deliveryService);

        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper,
                agentMapper, runMapper, executionService, taskService, projectMapper,
                mock(ApplicationEventPublisher.class), null, null, null, deliveryProvider);
        ReflectionTestUtils.setField(d, "enabled", true);
        return d;
    }

    private HubTask queuedTask(Path dir) {
        HubTask fresh = new HubTask();
        fresh.setId(137L);
        fresh.setTaskNo("TASK-10137");
        fresh.setTitle("只回复 OK");
        // 关键：进方法时是 QUEUED，不是 RUNNING —— 死循环里被反复领出来的就是这种
        fresh.setStatus(TaskStatus.QUEUED);
        fresh.setPrimaryAgentId(7L);
        fresh.setProjectId(1L);
        fresh.setWorktreePath(dir.toString());
        return fresh;
    }

    @Test
    @DisplayName("失败收尾的最后一次落库必须写 FAILED，不能把内存里的旧状态盖回去")
    void lastWritebackKeepsTheFailedStatus() throws Exception {
        Path dir = Files.createTempDirectory("hub-writeback-wt");
        HubTask fresh = queuedTask(dir);
        TaskDispatcher d = dispatcherFor(fresh);

        ReflectionTestUtils.invokeMethod(d, "failTask", fresh, "工作目录 /tmp/x 还归 TASK-19999（执行中）用着");

        ArgumentCaptor<HubTask> written = ArgumentCaptor.forClass(HubTask.class);
        verify(taskMapper, atLeastOnce()).updateById(written.capture());
        List<HubTask> all = written.getAllValues();
        HubTask last = all.get(all.size() - 1);

        assertEquals(TaskStatus.FAILED, last.getStatus(),
                "最后一次 updateById 写回的状态是 " + last.getStatus()
                        + "。taskMapper.transition 是直接打库的条件 UPDATE、不回写实体，"
                        + "所以 transition 之后必须把内存里的 fresh 也改成 FAILED，"
                        + "否则后面因为抓交付物补的那次 updateById 会把旧状态原样写回去 —— "
                        + "库里变回 QUEUED，调度器 5 秒后又领出来再失败一次，死循环。"
                        + "（实测 TASK-10137：12 秒里日志从 170 条涨到 185 条）");
    }

    @Test
    @DisplayName("内存实体本身也要是 FAILED —— 后面的收尾代码（广播、记忆、页面返回）都读它")
    void inMemoryEntityEndsUpFailed() throws Exception {
        Path dir = Files.createTempDirectory("hub-writeback-wt2");
        HubTask fresh = queuedTask(dir);
        TaskDispatcher d = dispatcherFor(fresh);

        ReflectionTestUtils.invokeMethod(d, "failTask", fresh, "工作目录 /tmp/x 还归 TASK-19999（执行中）用着");

        assertEquals(TaskStatus.FAILED, fresh.getStatus(),
                "failTask 返回后，调用方眼里这个任务必须已经是失败的");
        assertTrue(fresh.getFinishedAt() != null, "终态要带结束时间，否则 worktree 回收器看不到它");
    }
}
