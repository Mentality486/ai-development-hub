package com.aihub.task.service;

import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 并发提交同一 requestId 时，撞唯一键要返回既有任务，而不是报错。
 *
 * <p>这个缺陷是在压测里暴露的：12 个线程同时提交同一个 requestId，
 * 数据没错（库里只有 1 条），但 9 个请求收到「系统内部错误」。
 * 微信网络抖动重发正好是这种并发形态 —— 用户看到的是系统故障。
 *
 * <p>修法有两层，缺一层都不够：
 * <ol>
 *   <li>catch 住 {@code DuplicateKeyException} 并回查已有任务（第一层）；</li>
 *   <li>回查必须走 {@code REQUIRES_NEW} 的独立事务（第二层）。
 *       只做第一层时实测 12 个里仍有 5 个失败 —— {@code create} 带
 *       {@code @Transactional}，REPEATABLE READ 的读快照在第一次 SELECT 时就固定，
 *       别人刚提交的行在本事务里永远看不见。</li>
 * </ol>
 */
class TaskIdempotencyRaceTest {

    private HubTaskMapper taskMapper;
    private TaskIdempotencyLookup lookup;
    private TaskService service;

    /** 让 insert 抛 DuplicateKeyException —— 模拟并发下撞 uk_task_request_id。 */
    private void makeInsertCollide() {
        when(taskMapper.insert(any(HubTask.class))).thenThrow(
                new DuplicateKeyException("Duplicate entry 'race-1' for key 'uk_task_request_id'"));
    }

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        lookup = mock(TaskIdempotencyLookup.class);
        service = new TaskService(
                taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class),
                null,
                lookup);
        // 首次查被问两次：一次是"先查"（返回 null，表示当时确实没有），
        // 一次是撞键后的"回查"（返回另一个请求刚建好的那条）。
        when(taskMapper.selectOne(any())).thenReturn(null);
    }

    @Test
    @DisplayName("撞唯一键时返回已有任务，而不是抛异常")
    void returnsExistingTaskOnDuplicateKey() {
        HubTask winner = new HubTask();
        winner.setId(99L);
        winner.setTaskNo("TASK-10090");
        winner.setStatus("QUEUED");
        when(lookup.findByRequestId("race-1")).thenReturn(winner);
        makeInsertCollide();

        HubTask got = service.create(new TaskService.CreateRequest(
                "并发幂等", "请只回复 OK", "TESTING", "SIMPLE",
                null, null, null, 1L, "race-1"));

        assertEquals("TASK-10090", got.getTaskNo(), "应当返回赢家那条任务，而不是新建一条");
        assertEquals(99L, got.getId());
    }

    @Test
    @DisplayName("回查也查不到时才真的往上抛（说明不是 requestId 撞的）")
    void rethrowsWhenLookupFindsNothing() {
        when(lookup.findByRequestId(anyString())).thenReturn(null);
        makeInsertCollide();

        assertThrows(DuplicateKeyException.class, () -> service.create(
                new TaskService.CreateRequest("没有请求号", "请只回复 OK", "TESTING", "SIMPLE",
                        null, null, null, 1L, "race-2")),
                "查不到既有任务说明是别的唯一键冲突，必须暴露出来而不是吞掉");
    }

    @Test
    @DisplayName("没有 requestId 时不走幂等分支，撞键照旧抛")
    void withoutRequestIdDuplicateIsRethrown() {
        makeInsertCollide();

        assertThrows(DuplicateKeyException.class, () -> service.create(
                new TaskService.CreateRequest("没带请求号", "请只回复 OK", "TESTING", "SIMPLE",
                        null, null, null, 1L, null)));
    }

    @Test
    @DisplayName("幂等回查不参与正常路径：先查命中就直接返回，不会走到 insert")
    void hitBeforeInsertReturnsEarly() {
        HubTask exist = new HubTask();
        exist.setId(50L);
        exist.setTaskNo("TASK-10050");
        when(taskMapper.selectOne(any())).thenReturn(exist);

        HubTask got = service.create(new TaskService.CreateRequest(
                "重复提交", "请只回复 OK", "TESTING", "SIMPLE",
                null, null, null, 1L, "dup-1"));

        assertEquals("TASK-10050", got.getTaskNo());
        org.mockito.Mockito.verify(taskMapper, org.mockito.Mockito.never())
                .insert(org.mockito.ArgumentMatchers.<HubTask>any());
    }
}
