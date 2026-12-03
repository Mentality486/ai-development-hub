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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务列表的可见范围。
 *
 * <p>这个用例存在的理由：会不会有一个版本"在内存里过滤"？
 * 那时代码看起来完全正常 —— 过滤逻辑没错、权限判断也没错 ——
 * 但 {@code limit} 的含义变成了"全团队最近 N 条里挑出我的"，
 * 一个新加入的成员打开任务列表会是空的。这个现象<b>实测复现过</b>
 * （limit=5、团队有 20 条任务、新成员一条都看不到），
 * 而仅凭读代码很难发现，因为两段逻辑分开看都对。
 */
class TaskVisibilityTest {

    private HubTaskMapper taskMapper;
    private TaskService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        service = new TaskService(taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class),
                null,
                null);
    }

    private static HubTask task(String no) {
        HubTask t = new HubTask();
        t.setTaskNo(no);
        return t;
    }

    @Test
    @DisplayName("团队长拿到的是全团队的任务")
    void teamLeadSeesEverything() {
        when(taskMapper.selectRecent(anyInt())).thenReturn(List.of(task("TASK-1"), task("TASK-2")));

        List<HubTask> got = service.list(null, 5, 5L, true);

        assertEquals(2, got.size());
        // 走的是不带 user 条件的查询
        verify(taskMapper).selectRecent(5);
        verify(taskMapper, never()).selectRecentForUser(5L, 5);
    }

    @Test
    @DisplayName("普通成员走带 user 条件的 SQL，过滤下推到数据库")
    void memberUsesScopedQueryNotMemoryFilter() {
        when(taskMapper.selectRecentForUser(5L, 5)).thenReturn(List.of(task("TASK-1")));

        List<HubTask> got = service.list(null, 5, 5L, false);

        assertEquals(1, got.size());
        verify(taskMapper).selectRecentForUser(5L, 5);
        // 关键断言：绝不能先取全量再在内存里筛。
        // 一旦这里被改成 selectRecent + stream().filter，就会重新引入"新成员看不到任务"。
        verify(taskMapper, never()).selectRecent(anyInt());
    }

    @Test
    @DisplayName("带状态筛选时同样下推到 SQL")
    void memberStatusFilterAlsoScoped() {
        when(taskMapper.selectByStatusForUser("RUNNING", 5L, 10)).thenReturn(List.of(task("TASK-3")));

        List<HubTask> got = service.list("RUNNING", 10, 5L, false);

        assertEquals(1, got.size());
        verify(taskMapper, never()).selectByStatus(anyString(), anyInt());
    }

    @Test
    @DisplayName("无登录态（/v1 共享口令、定时任务）按全量返回")
    void noLoginMeansNoScoping() {
        when(taskMapper.selectRecent(anyInt())).thenReturn(List.of(task("TASK-1"), task("TASK-2")));

        List<HubTask> got = service.list(null, 50, null, false);

        // userId 为 null 时 viewAll 传什么都是全量：那两个入口本来就代表整个中枢，
        // 按"公共"裁剪会让微信正常、走 /v1 什么都不干，极难排查。
        assertEquals(2, got.size());
        verify(taskMapper).selectRecent(50);
    }

    @Test
    @DisplayName("ALL 与空状态等价，都走不限状态的分支")
    void allIsTreatedAsNoFilter() {
        when(taskMapper.selectRecentForUser(5L, 3)).thenReturn(List.of());

        assertTrue(service.list("ALL", 3, 5L, false).isEmpty());
        assertTrue(service.list("", 3, 5L, false).isEmpty());
        assertTrue(service.list(null, 3, 5L, false).isEmpty());

        verify(taskMapper, org.mockito.Mockito.times(3)).selectRecentForUser(5L, 3);
    }
}
