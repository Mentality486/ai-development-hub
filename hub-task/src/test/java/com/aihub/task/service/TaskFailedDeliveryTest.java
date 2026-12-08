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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 失败路径也必须抓交付物 —— 这是「改动文件 0 个」的直接病根。
 *
 * <p>现场（TASK-10135）：任务真的在 worktree 里改了 9 个文件、提交在 {@code 20aab8f}，
 * 详情页却写着「改动文件 0 个」，交付物面板整块是空的。同一份改动后来被另一个任务
 * 重做并合并进 {@code xiaoming}（{@code 5a7ad41}，两棵树完全相同）—— 也就是说
 * 活干了、成果是真的，只是<b>失败这条路上没有人去把它抓下来</b>。
 *
 * <p>这个用例钉的是"抓没抓"这个动作本身，而不是抓取逻辑（那部分由
 * {@code TaskDeliveryServiceTest} 用真 git 覆盖）。为什么要分开钉：
 * {@code collect} 早就写对了，写错的是<b>调用它的人</b> ——
 * {@code captureDelivery} 只被成功分支调用过，失败分支从来不走。
 * 只测 {@code collect} 的话，这个缺陷可以一直活着。
 */
class TaskFailedDeliveryTest {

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
     * 造一个"改了 9 个文件、已经自己提交过"的失败任务，跑一遍 failTask。
     *
     * @return 那一轮被抓到的 diffStat（从 updateById 的入参里捞）
     */
    private HubTask runFailTask(TaskDeliveryService.Changes changes,
                                TaskDeliveryService.Commit commit) throws Exception {
        HubTask task = new HubTask();
        task.setId(135L);
        task.setTaskNo("TASK-10135");
        task.setTitle("首样测试审批：判定合格时记录事项可不填");
        task.setStatus(TaskStatus.RUNNING);
        task.setPrimaryAgentId(7L);
        task.setProjectId(1L);
        // 目录必须是真实存在的：captureDelivery 第一件事就是 Files.isDirectory，
        // 这里用一个临时目录冒充工作区，抓取逻辑本身已被桩件接管。
        Path dir = Files.createTempDirectory("hub-fail-wt");
        task.setWorktreePath(dir.toString());

        HubTask fresh = new HubTask();
        fresh.setId(135L);
        fresh.setTaskNo("TASK-10135");
        fresh.setTitle(task.getTitle());
        fresh.setStatus(TaskStatus.RUNNING);
        fresh.setPrimaryAgentId(7L);
        fresh.setProjectId(1L);
        fresh.setWorktreePath(dir.toString());
        when(taskMapper.selectById(135L)).thenReturn(fresh);
        when(taskAgentMapper.selectByTask(135L)).thenReturn(List.of());
        AgentRegistry agent = new AgentRegistry();
        agent.setId(7L);
        agent.setAgentKey("claude-code");
        when(agentMapper.selectById(7L)).thenReturn(agent);

        when(deliveryService.collect(any(), any())).thenReturn(changes);
        when(deliveryService.commitsSince(any(), any())).thenReturn(List.of());
        when(deliveryService.allowLocalCommit(anyLong())).thenReturn(true);
        when(deliveryService.commitLocally(any(), anyString())).thenReturn(commit);

        org.springframework.beans.factory.ObjectProvider<TaskDeliveryService> deliveryProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(deliveryProvider.getIfAvailable()).thenReturn(deliveryService);

        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper,
                agentMapper, runMapper, executionService, taskService, projectMapper,
                mock(ApplicationEventPublisher.class), null, null, null, deliveryProvider);
        ReflectionTestUtils.setField(d, "enabled", true);

        ReflectionTestUtils.invokeMethod(d, "failTask", fresh, "复核未通过（有问题）：旧记录事项不会被清空");
        return fresh;
    }

    @Test
    @DisplayName("失败任务的改动被抓下来：diff_stat 写真实数字，不再是「改动文件 0 个」")
    void failedTaskStillCapturesDiff() throws Exception {
        TaskDeliveryService.Changes changes = new TaskDeliveryService.Changes(
                "M\tpms-server/A.java\nM\tpms-web/B.vue", "diff...", false, 232, 29, null);
        TaskDeliveryService.Commit commit = new TaskDeliveryService.Commit("20aab8f1c2d3", "msg");

        HubTask fresh = runFailTask(changes, commit);

        assertEquals("改动文件 2 个（+232/-29），已本地提交 20aab8f1", fresh.getDiffStat(),
                "失败任务的 diff_stat 必须来自真实抓取，否则页面上的「0 个」就是假的");
        assertEquals("20aab8f1c2d3", fresh.getCommitSha(),
                "提交号要落库，用户才能 checkout 到那一刻的成果");
    }

    @Test
    @DisplayName("失败原因里带上「改动在哪」，微信那头也能看到成果没丢")
    void failureReasonPointsAtTheWork() throws Exception {
        TaskDeliveryService.Changes changes = new TaskDeliveryService.Changes(
                "M\tpms-server/A.java", "diff...", false, 10, 2, null);
        TaskDeliveryService.Commit commit = new TaskDeliveryService.Commit("20aab8f1c2d3", "msg");

        HubTask fresh = runFailTask(changes, commit);

        String reason = fresh.getErrorMessage();
        assertNotNull(reason);
        assertTrue(reason.contains("复核未通过"), "原失败原因不能被吞掉：" + reason);
        assertTrue(reason.contains("改动没有丢"), "要让用户知道东西还在：" + reason);
        assertTrue(reason.contains("20aab8f"), "要说得出提交号：" + reason);
    }

    @Test
    @DisplayName("失败任务的改动不自动合并，只记一条说明 —— 没过验收的代码不该悄悄进主分支")
    void failedTaskIsNotAutoMerged() throws Exception {
        TaskDeliveryService.Changes changes = new TaskDeliveryService.Changes(
                "M\tpms-server/A.java", "diff...", false, 10, 2, null);
        TaskDeliveryService.Commit commit = new TaskDeliveryService.Commit("20aab8f1c2d3", "msg");

        runFailTask(changes, commit);

        ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
        verify(taskMapper, atLeastOnce()).setMergeResult(eq(135L), status.capture(),
                any(), anyString(), any());
        assertTrue(status.getAllValues().stream().noneMatch("MERGED"::equals),
                "失败任务被自动合并了 —— 那等于把没过验收的改动留在用户的分支上");
    }

    @Test
    @DisplayName("没有改动的失败任务：不编造提交号，也不写一句空的「改动没有丢」")
    void failureWithoutChangesStaysHonest() throws Exception {
        TaskDeliveryService.Changes empty = new TaskDeliveryService.Changes(
                null, null, false, 0, 0, null);
        TaskDeliveryService.Commit none = new TaskDeliveryService.Commit(null, "没有改动");

        HubTask fresh = runFailTask(empty, none);

        assertEquals("改动文件 0 个", fresh.getDiffStat());
        assertTrue(!fresh.getErrorMessage().contains("改动没有丢"),
                "本来就没改动，不该说「改动没有丢」：" + fresh.getErrorMessage());
        verify(taskMapper, never()).setCommitSha(anyLong(), anyString());
    }
}
