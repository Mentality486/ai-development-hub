package com.aihub.web.task;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.project.entity.HubProject;
import com.aihub.project.service.ProjectService;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 建任务失败时，必须把刚建出来的工作区还回去。
 *
 * <p>这个泄漏之所以要紧，不是"多占几十 MB"：那个目录在库里没有任何一行
 * 指向它，而回收器的候选集是从 hub_task 里取的 —— 它永远不在候选集里，
 * 只能靠人手工删。实测踩到两次（一次字段名传错触发"需求不能为空"，
 * 一次队列已满），每次都静静留下 20 多 MB。
 *
 * <p>反过来更要紧的是别删多了：任务<b>建成之后</b>那个工作区就归它所有，
 * 由回收器按保留期处理，这时候动它等于把正在跑的任务抽掉地板。
 */
class TaskCreateCleanupTest {

    private TaskService taskService;
    private WorktreeService worktreeService;
    private ProjectService projectService;
    private TaskController controller;

    @BeforeEach
    void setUp() {
        taskService = mock(TaskService.class);
        worktreeService = mock(WorktreeService.class);
        projectService = mock(ProjectService.class);
        controller = new TaskController(taskService,
                mock(com.aihub.task.service.TaskDispatcher.class),
                mock(com.aihub.system.audit.AuditService.class),
                mock(com.aihub.system.user.UserService.class));
        // 两个都是 @Autowired(required = false) 的字段注入，测试里手工塞进去
        ReflectionTestUtils.setField(controller, "worktreeService", worktreeService);
        ReflectionTestUtils.setField(controller, "projectService", projectService);

        HubProject p = new HubProject();
        p.setId(1L);
        p.setName("明景 PMS");
        p.setLocalPath("/home/x/projects/pms");
        p.setDefaultBranch("main");
        when(projectService.getById(1L)).thenReturn(p);
    }

    private TaskController.CreateTaskBody body(String requirement) {
        return new TaskController.CreateTaskBody(
                "t", requirement, null, null, null, null, 1L, null);
    }

    @Test
    @DisplayName("落库失败（比如需求为空）要把刚建的工作区删掉")
    void failedCreateRemovesTheWorktreeItJustMade() {
        when(worktreeService.create(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult(
                        "/home/x/ai-hub/worktrees/web-1-123", "task/web-1-123", "/home/x/projects/pms"));
        when(taskService.create(any())).thenThrow(
                new BusinessException(ErrorCode.PARAM_INVALID, "需求不能为空"));

        assertThrows(BusinessException.class, () -> controller.create(body("")));

        // 删的必须是**刚才创出来的那个 slug**，不能是任务号、也不能是目录名猜的。
        // 用 ArgumentCaptor 取实际传进去的值，而不是照抄我桩里写的常量 ——
        // slug 由控制器现算（web-<userId>-<timestamp>），写死常量等于没验。
        org.mockito.ArgumentCaptor<String> slug = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(worktreeService).remove(eq("/home/x/projects/pms"), slug.capture(), eq(true));
        org.junit.jupiter.api.Assertions.assertTrue(slug.getValue().startsWith("web-"),
                "清理用的 slug 应当是建工作区时那个，实际是 " + slug.getValue());
    }

    @Test
    @DisplayName("本来的异常要原样抛出去，不能被清理失败盖掉")
    void originalFailureIsNotSwallowedByCleanup() {
        when(worktreeService.create(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult(
                        "/home/x/ai-hub/worktrees/web-1-123", "task/web-1-123", "/home/x/projects/pms"));
        when(taskService.create(any())).thenThrow(
                new BusinessException(ErrorCode.PARAM_INVALID, "需求不能为空"));
        // 清理本身也炸：调用方看到的仍应是"需求不能为空"
        org.mockito.Mockito.doThrow(new RuntimeException("git 说这个目录删不掉"))
                .when(worktreeService).remove(anyString(), anyString(), anyBoolean());

        BusinessException e = assertThrows(BusinessException.class, () -> controller.create(body("")));

        // getCode() 返回 int，不是枚举 —— 直接 assertSame 会得到
        // "expected: <PARAM_INVALID> but was: <10001>" 这种自相矛盾的失败信息。
        org.junit.jupiter.api.Assertions.assertEquals(ErrorCode.PARAM_INVALID.getCode(), e.getCode());
    }

    @Test
    @DisplayName("调用方自己给了 cwd 就不归我们删")
    void explicitCwdIsNeverRemoved() {
        when(taskService.create(any())).thenThrow(
                new BusinessException(ErrorCode.PARAM_INVALID, "队列已满"));
        TaskController.CreateTaskBody withCwd = new TaskController.CreateTaskBody(
                "t", "x", null, null, null, "/home/x/projects/pms", 1L, null);

        assertThrows(BusinessException.class, () -> controller.create(withCwd));

        // 注意这里必须用 any() 而不是 anyString()：Mockito 的 anyString() 不匹配 null，
        // 而"调用方给的 cwd"这条路上 projectPath / slug 恰恰都是 null ——
        // 写成 anyString() 的话，就算代码真去 remove(null, null, true) 也验不出来。
        // 这个坑实测踩过：变异"失败时也把 cwd 当可撤销"完全没被抓到。
        verify(worktreeService, never()).remove(any(), any(), anyBoolean());
        verify(worktreeService, never()).create(any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("任务建成了就不能删——它会由回收器按保留期处理")
    void successfulCreateKeepsTheWorktree() {
        when(worktreeService.create(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult(
                        "/home/x/ai-hub/worktrees/web-1-123", "task/web-1-123", "/home/x/projects/pms"));
        com.aihub.task.entity.HubTask t = new com.aihub.task.entity.HubTask();
        t.setId(7L);
        t.setTaskNo("TASK-10200");
        t.setStatus(com.aihub.task.entity.TaskStatus.QUEUED);
        when(taskService.create(any())).thenReturn(t);

        controller.create(body("改一行 README"));

        verify(worktreeService, never()).remove(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("没装 git 实现时（null）不能因为清理而 NPE")
    void missingWorktreeServiceIsTolerated() {
        ReflectionTestUtils.setField(controller, "worktreeService", null);
        when(taskService.create(any())).thenThrow(
                new BusinessException(ErrorCode.PARAM_INVALID, "需求不能为空"));

        assertThrows(BusinessException.class, () -> controller.create(body("")));
    }
}
