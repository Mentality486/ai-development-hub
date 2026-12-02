package com.aihub.channel.service;

import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.system.llm.CommandService;
import com.aihub.task.service.TaskDispatcher;
import com.aihub.task.service.TaskService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 项目归属判定。
 *
 * <p><b>这组用例守的是一条安全线，不是功能</b>：早期 {@code resolveProject}
 * 在认不出项目时会静默退回"第一个 ACTIVE 项目"。后果不是报错，而是 ——
 * 用户在 B 项目下说"再改一下"，任务开在 A 项目的仓库里，Agent 真的建 worktree、
 * 真的改文件、真的编译，最后回一句"改完了"。用户以为改的是 B，实际改的是 A，
 * 而且这条错误链上没有任何一步会报警。
 *
 * <p>所以这里断言的绝大多数是"<b>没有</b>发生什么"：没建 worktree、没建任务、
 * 回复里要说清有哪些项目。功能对不对看得见，静默改错仓库看不见 ——
 * 后者才需要测试盯着。
 */
class ChannelTaskRouterProjectTest {

    private final CommandService commandService = mock(CommandService.class);
    private final TaskService taskService = mock(TaskService.class);
    private final TaskDispatcher dispatcher = mock(TaskDispatcher.class);
    private final WorktreeService worktreeService = mock(WorktreeService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);

    private ChannelTaskRouter router;

    @BeforeEach
    void setUp() {
        router = new ChannelTaskRouter(commandService, taskService, dispatcher,
                worktreeService, projectMapper, agentMapper, sessionMapper);
        when(commandService.detect(anyString()))
                .thenReturn(new CommandService.IntentResult(
                        CommandService.Intent.CREATE_TASK, "命中动作词：修改", "改一下登录"));
    }

    private static HubProject project(long id, String no, String name, String path) {
        HubProject p = new HubProject();
        p.setId(id);
        p.setProjectNo(no);
        p.setName(name);
        p.setLocalPath(path);
        p.setDefaultBranch("main");
        p.setProjectType(HubProject.TYPE_JAVA_MAVEN);
        return p;
    }

    private static ChannelSession session(Long projectId) {
        ChannelSession s = new ChannelSession();
        s.setId(3L);
        s.setSessionKey("sk-3");
        s.setExternalUserId("u1@im.wechat");
        s.setProjectId(projectId);
        return s;
    }

    @Test
    @DisplayName("多个项目都不认不出来时必须反问，不能拿第一个顶 —— 否则会改错仓库")
    void multipleProjectsWithoutHintAsksInsteadOfGuessing() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/home/wangchong/projects/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/home/wangchong/projects/energy")));

        var r = router.route(session(null), "把登录接口改一下");

        assertEquals(ChannelTaskRouter.Kind.QUERY, r.kind(), "应当反问，而不是派活");
        assertNull(r.taskNo(), "不能建任务");
        assertTrue(r.reply().contains("不确定要改哪个项目"), "要说清为什么不动手：" + r.reply());
        assertTrue(r.reply().contains("明景 PMS"), "要把候选项目列出来");
        assertTrue(r.reply().contains("能耗平台"), "要把候选项目列出来");

        // 这几条是真正的重点：一个 worktree、一个任务都不许建
        verify(worktreeService, never()).create(anyString(), anyString(), any(), anyBoolean());
        verify(taskService, never()).create(any());
    }

    @Test
    @DisplayName("只有一个项目时不必问，直接用")
    void singleProjectIsUsedDirectly() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/p/mgiot-pms")));
        when(worktreeService.create(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult("/w/t1", "task/t1", "/p/mgiot-pms"));
        var task = new com.aihub.task.entity.HubTask();
        task.setTaskNo("TASK-1");
        task.setStatus(com.aihub.task.entity.TaskStatus.QUEUED);
        task.setAnalysisSummary("类型=代码，拆解 2 步");
        when(taskService.create(any())).thenReturn(task);

        var r = router.route(session(null), "把登录接口改一下");

        assertEquals(ChannelTaskRouter.Kind.TASK, r.kind());
        assertEquals("TASK-1", r.taskNo());
    }

    @Test
    @DisplayName("会话已锚定项目时，下一句不用重复项目名")
    void boundSessionRemembersProject() {
        HubProject pms = project(1L, "PMS", "明景 PMS", "/p/mgiot-pms");
        when(projectMapper.selectActive()).thenReturn(List.of(
                pms, project(2L, "ENERGY", "能耗平台", "/p/energy")));
        when(worktreeService.create(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult("/w/t2", "task/t2", "/p/mgiot-pms"));
        var task = new com.aihub.task.entity.HubTask();
        task.setTaskNo("TASK-2");
        task.setStatus(com.aihub.task.entity.TaskStatus.QUEUED);
        when(taskService.create(any())).thenReturn(task);

        // 这句话完全没提项目名，全靠会话锚点
        var r = router.route(session(1L), "再改一下登录");

        assertEquals(ChannelTaskRouter.Kind.TASK, r.kind(), "该认得出来，不该反问");
        verify(worktreeService).create(org.mockito.ArgumentMatchers.eq("/p/mgiot-pms"),
                anyString(), any(), anyBoolean());
    }

    @Test
    @DisplayName("这句话点名了别的项目时，锚点要改过去")
    void explicitMentionOverridesBinding() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/p/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/p/energy")));
        when(worktreeService.create(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult("/w/t3", "task/t3", "/p/energy"));
        var task = new com.aihub.task.entity.HubTask();
        task.setTaskNo("TASK-3");
        task.setStatus(com.aihub.task.entity.TaskStatus.QUEUED);
        when(taskService.create(any())).thenReturn(task);

        // 会话原本锚在 PMS，但这句话明确说了"能耗平台"
        router.route(session(1L), "能耗平台里的登录要改一下");

        verify(worktreeService).create(org.mockito.ArgumentMatchers.eq("/p/energy"),
                anyString(), any(), anyBoolean());
        // 锚点也要跟着改，否则下一句"再改一下"会退回旧的
        verify(sessionMapper).bindProject(anyLong(), org.mockito.ArgumentMatchers.eq(2L));
    }

    @Test
    @DisplayName("按路径末段认项目 —— 用户嘴上说的是目录名")
    void matchesByDirectoryName() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/home/wangchong/projects/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/p/energy")));
        when(worktreeService.create(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(new WorktreeService.WorktreeResult("/w/t4", "task/t4", "/p/mgiot-pms"));
        var task = new com.aihub.task.entity.HubTask();
        task.setTaskNo("TASK-4");
        task.setStatus(com.aihub.task.entity.TaskStatus.QUEUED);
        when(taskService.create(any())).thenReturn(task);

        // 库里名字是「明景 PMS」，用户说的是目录名 mgiot-pms
        router.route(session(null), "mgiot-pms 里的登录改一下");

        verify(worktreeService).create(org.mockito.ArgumentMatchers.eq("/home/wangchong/projects/mgiot-pms"),
                anyString(), any(), anyBoolean());
    }

    @Test
    @DisplayName("编号不能被更长单词误命中：PMS 不该匹配 PMSServer")
    void projectNoNeedsWordBoundary() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/p/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/p/energy")));

        var r = router.route(session(null), "帮我看看 PMSServer 这个类");

        // 认不出来 → 反问，而不是因为 "PMS" 是 "PMSServer" 的前缀就选中 PMS
        assertEquals(ChannelTaskRouter.Kind.QUERY, r.kind());
        assertTrue(r.reply().contains("不确定要改哪个项目"));
        verify(worktreeService, never()).create(anyString(), anyString(), any(), anyBoolean());
    }

    @Test
    @DisplayName("锚定的项目被归档后，不能悄悄换成别的项目")
    void archivedBoundProjectDoesNotSilentlySwitch() {
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/p/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/p/energy")));

        // 会话锚在 9，但 9 已经不在 ACTIVE 列表里了
        var r = router.route(session(9L), "再改一下登录");

        assertEquals(ChannelTaskRouter.Kind.QUERY, r.kind(), "应当反问，不能换成别的项目");
        verify(worktreeService, never()).create(anyString(), anyString(), any(), anyBoolean());
    }

    @Test
    @DisplayName("没有任何项目时，要说清是先去登记项目")
    void noProjectsAtAll() {
        when(projectMapper.selectActive()).thenReturn(List.of());

        var r = router.route(session(null), "把登录接口改一下");

        assertEquals(ChannelTaskRouter.Kind.QUERY, r.kind());
        assertTrue(r.reply().contains("还没有任何在用的项目"), r.reply());
        assertTrue(r.reply().contains("项目中心"), "要告诉人下一步去哪做");
        verify(taskService, never()).create(any());
    }

    @Test
    @DisplayName("聊天档也要把项目 id 带出去")
    void chatCarriesProjectContext() {
        when(commandService.detect(anyString()))
                .thenReturn(new CommandService.IntentResult(
                        CommandService.Intent.CHAT, "没有动作词", "它的登录模块在哪"));
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/p/mgiot-pms")));

        var r = router.route(session(1L), "它的登录模块在哪");

        assertEquals(ChannelTaskRouter.Kind.CHAT, r.kind());
        assertEquals(1L, r.projectId(), "聊天也要知道在说哪个项目，否则接不上上一句");
    }

    @Test
    @DisplayName("闲聊里提到项目也要绑上 —— 那是后面派活的线索")
    void mentionDuringChatBindsSession() {
        when(commandService.detect(anyString()))
                .thenReturn(new CommandService.IntentResult(
                        CommandService.Intent.CHAT, "没有动作词", "介绍一下 mgiot-pms"));
        when(projectMapper.selectActive()).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/home/wangchong/projects/mgiot-pms"),
                project(2L, "ENERGY", "能耗平台", "/p/energy")));

        var r = router.route(session(null), "介绍一下 mgiot-pms");

        assertNotNull(r.projectId());
        assertEquals(1L, r.projectId());
        verify(sessionMapper).bindProject(anyLong(), org.mockito.ArgumentMatchers.eq(1L));
    }
}
