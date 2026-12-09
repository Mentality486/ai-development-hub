package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M8「失败原因信息量不足」的收口测试。
 *
 * <p>实测 TASK-10004 的失败原因只有一句「步骤 1 执行失败：未取得执行结果」，
 * TASK-10006「给 MathUtil 加方法」记成 SUCCESS、改动文件 0 个、报告里无一字解释。
 * 这两个症状的共同点是系统知道真相却没说出来 —— 这组测试钉住的就是"说出来"：
 * 超时要说等了多久、还留没留东西；改代码的任务交白卷要在报告里点一行。
 */
class TaskFailureReasonTest {

    // ---------- 超时文案 ----------

    @Test
    void timeoutReasonSaysHowLongAndWhatHappened() {
        String why = TaskDispatcher.stepTimeoutReason(5 * 60_000L, "RUNNING", 42L);
        assertTrue(why.contains("5 分钟"), "要说清等了多久：" + why);
        assertTrue(why.contains("RUNNING"), "要带上最后的快照状态：" + why);
        assertTrue(why.contains("叫停"), "要说明已经叫停，不再白烧：" + why);
        assertTrue(why.contains("run #42"), "要能顺藤摸瓜找到执行日志：" + why);
        assertTrue(why.contains("工作区"), "要说清改动还在，不会丢：" + why);
        assertFalse(why.contains("无更多信息"), "不能再出现那句零信息量的兜底话");
    }

    @Test
    void timeoutReasonHandlesNullStatusAndRunId() {
        String why = TaskDispatcher.stepTimeoutReason(30_000L, null, null);
        assertTrue(why.contains("1 分钟"), "不足一分钟也至少说 1 分钟，不能出 0：" + why);
        assertTrue(why.contains("未知"), "状态拿不到就明说未知：" + why);
        assertFalse(why.contains("run #"), "没有 runId 就不带 run 引用：" + why);
    }

    // ---------- awaitRun 的超时标记 ----------

    @Test
    void awaitRunFlagsTimeoutWhenRunNeverFinishes() {
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun running = new AgentRun();
        running.setId(9L);
        running.setStatus(AgentRun.STATUS_RUNNING);
        when(runMapper.selectById(9L)).thenReturn(running);

        TaskDispatcher d = new TaskDispatcher(mock(HubTaskMapper.class), mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class), mock(AgentRegistryMapper.class), runMapper,
                mock(AgentExecutionService.class), null, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);

        TaskDispatcher.RunWait wait = ReflectionTestUtils.invokeMethod(d, "awaitRun", 9L, 0L);
        assertNotNull(wait);
        assertTrue(wait.timedOut(), "到点仍是 RUNNING 必须标记超时，不能只回快照");
        assertEquals(AgentRun.STATUS_RUNNING, wait.run().getStatus());
    }

    @Test
    void awaitRunDoesNotFlagTimeoutOnTerminalRun() {
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentRun done = new AgentRun();
        done.setId(10L);
        done.setStatus(AgentRun.STATUS_SUCCESS);
        when(runMapper.selectById(10L)).thenReturn(done);

        TaskDispatcher d = new TaskDispatcher(mock(HubTaskMapper.class), mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class), mock(AgentRegistryMapper.class), runMapper,
                mock(AgentExecutionService.class), null, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);

        TaskDispatcher.RunWait wait = ReflectionTestUtils.invokeMethod(d, "awaitRun", 10L, 0L);
        assertNotNull(wait);
        assertFalse(wait.timedOut(), "终态就是真结束，不是超时");
    }

    // ---------- executeStep 的超时接线 ----------

    @Test
    void executeStepTimeoutCancelsRunAndFailsWithReadableReason() {
        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        TaskStepMapper stepMapper = mock(TaskStepMapper.class);
        TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
        AgentRunMapper runMapper = mock(AgentRunMapper.class);
        AgentExecutionService executionService = mock(AgentExecutionService.class);
        TaskService taskService = new TaskService(taskMapper, stepMapper, taskAgentMapper,
                mock(TaskLogMapper.class), mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class), executionService, null, null);

        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper,
                mock(AgentRegistryMapper.class), runMapper, executionService, taskService,
                mock(HubProjectMapper.class), mock(ApplicationEventPublisher.class), null, null);

        AgentRegistry agent = new AgentRegistry();
        agent.setId(7L);
        agent.setAgentKey("codex");
        agent.setDisplayName("Codex");

        HubTask task = new HubTask();
        task.setId(135L);
        task.setTaskNo("TASK-10135");

        TaskStep step = new TaskStep();
        step.setId(1L);
        step.setTaskId(135L);
        step.setSeq(1);
        step.setTitle("改点东西");

        AgentSession session = new AgentSession();
        session.setId(77L);
        session.setSessionKey("sk-1");
        session.setAcpSessionId("acp-1");
        session.setModel("gpt-test");

        AgentRun run = new AgentRun();
        run.setId(9L);
        run.setRunNo("r-9");
        run.setStatus(AgentRun.STATUS_RUNNING);

        when(executionService.createSession(eq("codex"), anyString(), anyString())).thenReturn(session);
        when(taskAgentMapper.selectByTask(135L)).thenReturn(List.of());
        when(executionService.startRun(anyString(), anyString(), any(), any())).thenReturn(run);
        when(executionService.pendingApprovalOf(9L)).thenReturn(null);
        when(runMapper.selectById(9L)).thenReturn(run);
        when(stepMapper.countByTask(135L)).thenReturn(1);

        // stepTimeoutMs 字段默认 0（@Value 在纯 new 下不生效），awaitRun 立即超时，
        // 正好走到新增的超时分支。
        TaskDispatcher.StepOutcome outcome =
                ReflectionTestUtils.invokeMethod(d, "executeStep", task, step, agent, "/tmp/wt");

        assertNotNull(outcome);
        assertNull(outcome.approvalNo(), "超时不是挂审批");
        assertFalse(outcome.queueBack(), "超时不是排队");
        assertNotNull(outcome.run());
        assertTrue(outcome.reason().contains("超时"), "失败原因必须点明超时：" + outcome.reason());
        assertTrue(outcome.reason().contains("RUNNING"), "要带上最后状态：" + outcome.reason());
        assertTrue(outcome.reason().contains("run #9"), "要带上 run 引用：" + outcome.reason());
        // 步骤已经判负，必须叫停还在跑的 Agent，不能让它继续白烧模型调用。
        verify(executionService).cancel(9L);
    }

    // ---------- 改代码任务交白卷 ----------

    @Test
    void zeroChangeWarnsForCodeChangeAndBugFix() {
        String code = TaskDispatcher.zeroChangeWarning("CODE_CHANGE", null, null);
        assertNotNull(code, "改代码的任务零改动必须提醒");
        assertTrue(code.contains("代码开发"));
        assertTrue(code.contains("没有检测到任何改动"));

        String fix = TaskDispatcher.zeroChangeWarning("BUG_FIX", "  ", "");
        assertNotNull(fix, "空白清单也算零改动：" + fix);
        assertTrue(fix.contains("缺陷修复"));
    }

    @Test
    void zeroChangeSilentForNonCodeTypes() {
        assertNull(TaskDispatcher.zeroChangeWarning("ANALYSIS", null, null),
                "只读盘点本来就不改文件");
        assertNull(TaskDispatcher.zeroChangeWarning("DOCUMENT", null, null));
        assertNull(TaskDispatcher.zeroChangeWarning("OTHER", null, null));
        assertNull(TaskDispatcher.zeroChangeWarning(null, null, null));
    }

    @Test
    void zeroChangeSilentWhenFilesOrCommitExist() {
        assertNull(TaskDispatcher.zeroChangeWarning("CODE_CHANGE", "M pms-server/A.java", null),
                "有文件清单就是有改动");
        assertNull(TaskDispatcher.zeroChangeWarning("CODE_CHANGE", null, "20aab8f1d17c376d"),
                "Agent 自己提交过也算有改动，不会因为工作区干净而漏计");
    }

    /**
     * 不只要纯函数对，还要它真的被报告用上 —— 防那种"函数有测试、没人调用"的假覆盖。
     * TASK-10006 的教训：系统里"能发现"的逻辑（emptyOutputToday）早就存在，
     * 没接进用户看得到的地方等于没有。
     */
    @Test
    void resultSummaryIncludesZeroChangeWarningForCodeTasks()
            throws ReflectiveOperationException {
        Class<?> boClass = Class.forName("com.aihub.task.service.TaskDispatcher$BuildOutcome");
        var boCtor = boClass.getDeclaredConstructor(String.class, String.class, String.class,
                String.class, String.class);
        boCtor.setAccessible(true);
        Object bo = boCtor.newInstance("SUCCESS", "SKIPPED", "改动文件 0 个", "验收通过", "");

        Class<?> mergeClass = Class.forName("com.aihub.task.service.TaskDispatcher$MergeOutcome");
        var mergeCtor = mergeClass.getDeclaredConstructor(String.class, String.class);
        mergeCtor.setAccessible(true);
        Object merged = mergeCtor.newInstance("SKIPPED", "没有可合并的提交");

        HubTaskMapper taskMapper = mock(HubTaskMapper.class);
        TaskStepMapper stepMapper = mock(TaskStepMapper.class);
        TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);
        TaskService taskService = new TaskService(taskMapper, stepMapper, taskAgentMapper,
                mock(TaskLogMapper.class), mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class), mock(AgentExecutionService.class), null, null);
        TaskDispatcher d = new TaskDispatcher(taskMapper, stepMapper, taskAgentMapper,
                mock(AgentRegistryMapper.class), mock(AgentRunMapper.class),
                mock(AgentExecutionService.class), taskService, mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class), null, null);
        when(stepMapper.countByTask(1L)).thenReturn(1);
        when(stepMapper.countSuccess(1L)).thenReturn(1);

        AgentRegistry agent = new AgentRegistry();
        agent.setId(7L);
        agent.setAgentKey("codex");
        agent.setDisplayName("Codex");

        HubTask task = new HubTask();
        task.setId(1L);
        task.setTaskNo("TASK-10006");
        task.setTaskType("CODE_CHANGE");

        AgentRun lastRun = new AgentRun();
        lastRun.setFilesChanged(0);
        lastRun.setAddedLines(0);
        lastRun.setDeletedLines(0);

        String summary = ReflectionTestUtils.invokeMethod(d, "buildResultSummary",
                task, agent, lastRun, bo, null, null, merged);
        assertNotNull(summary);
        assertTrue(summary.contains("没有检测到任何改动"),
                "改代码的任务零改动，报告里必须有一行点出来：\n" + summary);

        // 对照组：同结构但类型是只读分析，就不该出现这行提醒。
        task.setTaskType("ANALYSIS");
        String readonly = ReflectionTestUtils.invokeMethod(d, "buildResultSummary",
                task, agent, lastRun, bo, null, null, merged);
        assertNotNull(readonly);
        assertFalse(readonly.contains("没有检测到任何改动"),
                "只读任务零改动是正常的，不该提醒：\n" + readonly);
    }
}
