package com.aihub.task.service;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import com.aihub.project.mapper.HubProjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * "这一轮在干活的那个 Agent，对应哪条参战记录"——必须认 PRIMARY，不能只认 agent_id。
 *
 * <p>缺陷现场（TASK-10123，实测）：换将重试后主执行者从 Claude Code 变成 Codex，
 * 而 Codex 在这条任务上还留着一条上一轮的 REVIEWER 记录（id 更小，排在
 * {@code selectByTask} 结果前面）。旧代码 {@code filter(ta -> ta.getAgentId().equals(...))}
 * 只比 agent_id，于是：
 * <ul>
 *   <li>建会话时命中的是复核记录 —— 复核记录被标成"执行中"并挂上会话，
 *       真正的新 PRIMARY 记录 {@code session_id} 永远是 NULL；</li>
 *   <li>收尾时同样把复核记录标成 DONE，新主记录停在"已分配"；</li>
 *   <li>连带把 {@code TaskService.retry} 刚重置成 ASSIGNED 的复核者又改回 RUNNING，
 *       下一轮 {@code ReviewPlanner} 判"复核者上一次已经执行过，本轮不重复复核"，
 *       上一轮复核说的"有问题"就这么被无声吞掉，任务照样 SUCCESS。</li>
 * </ul>
 *
 * <p>所以这里钉住的不是"能不能找到一个 agent"，而是"找到的那个必须是主执行者"。
 */
class TaskParticipantRoleTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final TaskAgentMapper taskAgentMapper = mock(TaskAgentMapper.class);

    private TaskDispatcher dispatcher() {
        return new TaskDispatcher(
                taskMapper,
                mock(TaskStepMapper.class),
                taskAgentMapper,
                mock(AgentRegistryMapper.class),
                mock(AgentRunMapper.class),
                mock(AgentExecutionService.class),
                mock(TaskService.class),
                mock(HubProjectMapper.class),
                mock(ApplicationEventPublisher.class),
                null,
                null);
    }

    private HubTask task() {
        HubTask t = new HubTask();
        t.setId(123L);
        t.setTaskNo("TASK-10123");
        return t;
    }

    private AgentRegistry agent(Long id, String key) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(key);
        return a;
    }

    private TaskAgent record(Long id, Long agentId, String role, String status) {
        TaskAgent ta = new TaskAgent();
        ta.setId(id);
        ta.setTaskId(123L);
        ta.setAgentId(agentId);
        ta.setRole(role);
        ta.setStatus(status);
        return ta;
    }

    @Test
    @DisplayName("同一 Agent 既有复核记录又有主记录时，必须返回主记录")
    void primaryWinsOverReviewerOfSameAgent() {
        // 现场的原始顺序：id 小的 REVIEWER 排在前面
        when(taskAgentMapper.selectByTask(123L)).thenReturn(List.of(
                record(115L, 1L, TaskAgent.ROLE_PRIMARY, TaskAgent.STATUS_FAILED),
                record(116L, 2L, TaskAgent.ROLE_REVIEWER, TaskAgent.STATUS_DONE),
                record(117L, 2L, TaskAgent.ROLE_PRIMARY, TaskAgent.STATUS_ASSIGNED)));

        TaskAgent got = dispatcher().primaryRecord(task(), agent(2L, "codex"));

        assertNotNull(got, "换了将之后必须还能找到主执行记录");
        assertEquals(117L, got.getId());
        assertEquals(TaskAgent.ROLE_PRIMARY, got.getRole());
    }

    @Test
    @DisplayName("永远不能把复核记录当成主执行记录返回")
    void neverReturnsReviewer() {
        when(taskAgentMapper.selectByTask(123L)).thenReturn(List.of(
                record(116L, 2L, TaskAgent.ROLE_REVIEWER, TaskAgent.STATUS_ASSIGNED)));

        assertNull(dispatcher().primaryRecord(task(), agent(2L, "codex")),
                "只有复核记录时应当返回 null，而不是把复核者当成干活的人");
    }

    @Test
    @DisplayName("本 Agent 没有主记录时退回别的主记录，也不退回复核记录")
    void fallsBackToOtherPrimaryNotReviewer() {
        when(taskAgentMapper.selectByTask(123L)).thenReturn(List.of(
                record(110L, 1L, TaskAgent.ROLE_PRIMARY, TaskAgent.STATUS_FAILED),
                record(111L, 3L, TaskAgent.ROLE_REVIEWER, TaskAgent.STATUS_RUNNING)));

        TaskAgent got = dispatcher().primaryRecord(task(), agent(2L, "codex"));

        assertNotNull(got);
        assertEquals(110L, got.getId(), "退回的必须是一条 PRIMARY");
    }

    @Test
    @DisplayName("一条参战记录都没有时返回 null，不能抛异常")
    void emptyParticipantsIsNull() {
        when(taskAgentMapper.selectByTask(123L)).thenReturn(List.of());
        assertNull(dispatcher().primaryRecord(task(), agent(2L, "codex")));
    }

    @Test
    @DisplayName("task 或 agent 为空时安全返回 null")
    void nullInputsAreSafe() {
        assertNull(dispatcher().primaryRecord(null, agent(2L, "codex")));
        when(taskAgentMapper.selectByTask(123L)).thenReturn(List.of(
                record(117L, 2L, TaskAgent.ROLE_PRIMARY, TaskAgent.STATUS_ASSIGNED)));
        assertNotNull(dispatcher().primaryRecord(task(), null),
                "agent 传空时应退回任意 PRIMARY，而不是漏掉收尾");
    }
}
