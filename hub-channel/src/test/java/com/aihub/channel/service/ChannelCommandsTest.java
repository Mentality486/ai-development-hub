package com.aihub.channel.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.service.TaskService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 斜杠命令。
 *
 * <p><b>这组用例守的是"命令真的分得开"</b>。体检报告 S2 记的缺陷不是"某条命令
 * 写错了"，而是五条命令<b>返回一字不差的一段话</b> —— 因为 detect 对任何
 * {@code /} 开头的输入都只回一句 {@code QUERY("斜杠命令")}，然后一律走
 * {@code answerQuery}。功能看上去都在（发了有回复），实际一条也没实现。
 *
 * <p>所以这里最要紧的断言是 {@code commandsAreNotAllTheSame}：把六条命令
 * 各跑一遍，要求两两不同。只断言"返回非空"是抓不到那个缺陷的 ——
 * 缺陷状态下每条都非空。
 */
class ChannelCommandsTest {

    private final TaskService taskService = mock(TaskService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);

    private ChannelCommands commands;
    private ChannelSession session;

    @BeforeEach
    void setUp() {
        commands = new ChannelCommands(taskService, projectMapper, agentMapper, userMapper);
        session = new ChannelSession();
        session.setId(2L);
        session.setUserId(1L);
        session.setSessionKey("ff6753b09bceb53e13e859facdcb2bf5181ce3e4");
        when(userMapper.selectById(anyLong())).thenReturn(null);
        when(projectMapper.selectActiveForUser(anyLong())).thenReturn(List.of());
        when(projectMapper.selectActive()).thenReturn(List.of());
        when(agentMapper.selectAll()).thenReturn(List.of());
        when(taskService.listForViewer(any(), anyInt(), any(), any(Boolean.class)))
                .thenReturn(List.of());
        when(taskService.summaryForViewer(any(), any(Boolean.class)))
                .thenReturn(java.util.Map.of("total", 0, "running", 0, "today", 0,
                        "byStatus", java.util.Map.of()));
    }

    @Test
    @DisplayName("六条命令必须返回内容不同的话")
    void commandsAreNotAllTheSame() {
        String help = commands.handle("/help", session).reply();
        String agents = commands.handle("/agents", session).reply();
        String status = commands.handle("/status", session).reply();
        String tasks = commands.handle("/tasks", session).reply();
        String projects = commands.handle("/projects", session).reply();

        // 两两不同。缺陷状态下这五条全都等于同一段任务概况。
        java.util.Set<String> distinct = new java.util.HashSet<>(
                List.of(help, agents, status, tasks, projects));
        assertEquals(5, distinct.size(),
                "有命令返回了和别人一样的话，等于没实现：" + distinct);
    }

    @Test
    @DisplayName("/help 要列出全部命令名")
    void helpListsEveryCommand() {
        String r = commands.handle("/help", session).reply();
        for (String c : new String[]{"/help", "/agents", "/status", "/tasks", "/projects", "/cancel"}) {
            assertTrue(r.contains(c), "/help 里没有 " + c + "：\n" + r);
        }
    }

    @Test
    @DisplayName("不认识的命令要明确说不认识，不能掉回聊天")
    void unknownCommandSaysSo() {
        ChannelCommands.Result r = commands.handle("/hlp", session);
        assertTrue(r.handled(), "/hlp 应当被当作命令处理（打错字也要看得见）");
        assertTrue(r.reply().contains("没有 /hlp"), r.reply());
        assertTrue(r.reply().contains("/help"), "要告诉用户去哪看清单：" + r.reply());
    }

    @Test
    @DisplayName("/agents 报中文状态与并发占用")
    void agentsShowsChineseStatusAndOccupancy() {
        AgentRegistry a = agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE);
        a.setCurrentSessions(1);
        a.setMaxConcurrency(2);
        a.setVersion("2.1.332");
        when(agentMapper.selectAll()).thenReturn(List.of(a));

        String r = commands.handle("/agents", session).reply();
        assertTrue(r.contains("Claude Code"), r);
        assertTrue(r.contains("在线"), "状态要翻成中文：" + r);
        assertTrue(r.contains("1/2"), "要报并发占用：" + r);
        assertTrue(r.contains("v2.1.332"), r);
        assertTrue(r.contains("现在能接活的有 1 个"), r);
    }

    @Test
    @DisplayName("离线 Agent 不算能接活")
    void offlineAgentIsNotCountedAsUsable() {
        when(agentMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.OFFLINE),
                agent(2L, "codex", "Codex", AgentStatus.ONLINE)));

        String r = commands.handle("/agents", session).reply();
        assertTrue(r.contains("离线"), r);
        assertTrue(r.contains("现在能接活的有 1 个"), r);
        assertTrue(r.contains("派活会被拒绝") == false, "还有一个能用，不该说不接活：" + r);
    }

    @Test
    @DisplayName("一个可用的都没有时要明说派活会被拒绝")
    void noUsableAgentSaysDispatchWillFail() {
        when(agentMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.OFFLINE)));
        String r = commands.handle("/agents", session).reply();
        assertTrue(r.contains("现在能接活的有 0 个"), r);
        assertTrue(r.contains("派活会被拒绝"), r);
    }

    @Test
    @DisplayName("错误状态要带最近错误，正常状态不带")
    void errorStatusCarriesLastError() {
        AgentRegistry bad = agent(1L, "codex", "Codex", AgentStatus.ERROR);
        bad.setLastError("ACP 握手超时");
        when(agentMapper.selectAll()).thenReturn(List.of(bad));
        String withErr = commands.handle("/agents", session).reply();
        assertTrue(withErr.contains("ACP 握手超时"), withErr);

        AgentRegistry ok = agent(1L, "codex", "Codex", AgentStatus.ONLINE);
        ok.setLastError("上次的旧错误");
        when(agentMapper.selectAll()).thenReturn(List.of(ok));
        String noErr = commands.handle("/agents", session).reply();
        assertFalse(noErr.contains("上次的旧错误"),
                "在线状态挂一串历史错误只会让人以为现在还坏着：" + noErr);
    }

    @Test
    @DisplayName("/tasks 用 viewer 口径查，不用全量")
    void tasksUsesViewerScope() {
        when(taskService.listForViewer(any(), anyInt(), any(), any(Boolean.class)))
                .thenReturn(List.of(task("TASK-10020", TaskStatus.CANCELLED, "记住：订单模块重构")));

        String r = commands.handle("/tasks", session).reply();
        assertTrue(r.contains("TASK-10020"), r);
        // 关键断言：绝对不能调那个 userId==null 就返回全量的重载
        verify(taskService).listForViewer(isNull(), anyInt(), eq(1L), any(Boolean.class));
        verify(taskService, never()).list(any(), anyInt());
    }

    @Test
    @DisplayName("/status 用 viewer 口径统计，不用全量")
    void statusUsesViewerScope() {
        when(taskService.summaryForViewer(any(), any(Boolean.class)))
                .thenReturn(java.util.Map.of("total", 3, "running", 1, "today", 2,
                        "byStatus", java.util.Map.of(TaskStatus.RUNNING, 1)));

        String r = commands.handle("/status", session).reply();
        assertTrue(r.contains("共 3 个"), r);
        assertTrue(r.contains("执行中 1"), r);
        verify(taskService).summaryForViewer(eq(1L), any(Boolean.class));
        // summary() 是全团队口径（Web 首页用），命令里用它就会泄露别人的任务量
        verify(taskService, never()).summary();
    }

    @Test
    @DisplayName("/projects 列出可用项目并标出会话锚点")
    void projectsMarksAnchoredOne() {
        session.setProjectId(1L);
        when(projectMapper.selectActiveForUser(anyLong())).thenReturn(List.of(
                project(1L, "PMS", "明景 PMS", "/home/wangchong/projects/mgiot-pms"),
                project(4L, "ai-development-hub", "研发中枢", "/home/wangchong/projects/ai-development-hub")));

        String r = commands.handle("/projects", session).reply();
        assertTrue(r.contains("明景 PMS"), r);
        assertTrue(r.contains("研发中枢"), r);
        assertTrue(r.contains("这段对话现在锚在它上面"), "要标出当前锚点：" + r);
    }

    @Test
    @DisplayName("/cancel 缺参数要说格式，不能猜")
    void cancelWithoutArgumentExplainsFormat() {
        String r = commands.handle("/cancel", session).reply();
        assertTrue(r.contains("/cancel TASK-10001"), r);
        verify(taskService, never()).cancel(anyString());
    }

    @Test
    @DisplayName("/cancel 别人的任务要拒绝，且说清是权限不是打错字")
    void cancelForeignTaskIsRefused() {
        when(taskService.canOperate("TASK-10001", 1L, false)).thenReturn(false);
        HubTask other = task("TASK-10001", TaskStatus.RUNNING, "别人的活");
        other.setUserId(9L);
        when(taskService.getByNo("TASK-10001")).thenReturn(other);

        String r = commands.handle("/cancel TASK-10001", session).reply();
        assertTrue(r.contains("不归你管"), "要说清是权限问题：" + r);
        verify(taskService, never()).cancel(anyString());
    }

    @Test
    @DisplayName("/cancel 不存在的任务要说不存在")
    void cancelMissingTaskSaysNotFound() {
        when(taskService.canOperate("TASK-99999", 1L, false)).thenReturn(false);
        when(taskService.getByNo("TASK-99999"))
                .thenThrow(new com.aihub.common.BusinessException(
                        com.aihub.common.ErrorCode.TASK_NOT_FOUND));

        String r = commands.handle("/cancel TASK-99999", session).reply();
        assertTrue(r.contains("没有 TASK-99999"), r);
        assertTrue(r.contains("/tasks"), "要告诉用户去哪找号：" + r);
    }

    @Test
    @DisplayName("/cancel 自己的任务真的取消，并给任务号")
    void cancelOwnTaskSucceeds() {
        when(taskService.canOperate("TASK-10020", 1L, false)).thenReturn(true);
        when(taskService.cancel("TASK-10020"))
                .thenReturn(task("TASK-10020", TaskStatus.CANCELLED, "订单模块重构"));

        String r = commands.handle("/cancel task-10020", session).reply();
        assertTrue(r.contains("已取消 TASK-10020"), "任务号大小写要被规范化：" + r);
        verify(taskService).cancel("TASK-10020");
    }

    @Test
    @DisplayName("取消已经是终态的任务，BusinessException 的话原样透传")
    void cancelTerminalTaskPassesThroughReason() {
        when(taskService.canOperate("TASK-10018", 1L, false)).thenReturn(true);
        when(taskService.cancel("TASK-10018"))
                .thenThrow(new com.aihub.common.BusinessException(
                        com.aihub.common.ErrorCode.TASK_STATE_INVALID,
                        "任务已是终态（成功），无法取消"));

        String r = commands.handle("/cancel TASK-10018", session).reply();
        assertTrue(r.contains("任务已是终态"), r);
    }

    @Test
    @DisplayName("团队长能取消别人的任务")
    void teamLeadMayCancelOthers() {
        SysUser lead = new SysUser();
        lead.setId(1L);
        lead.setTeamLead(true);
        when(userMapper.selectById(1L)).thenReturn(lead);
        when(taskService.canOperate("TASK-10001", 1L, true)).thenReturn(true);
        when(taskService.cancel("TASK-10001"))
                .thenReturn(task("TASK-10001", TaskStatus.CANCELLED, "别人的活"));

        String r = commands.handle("/cancel TASK-10001", session).reply();
        assertTrue(r.contains("已取消"), r);
        verify(taskService).canOperate("TASK-10001", 1L, true);
    }

    @Test
    @DisplayName("没绑账号的人只能看无归属任务，不算团队长")
    void unboundSessionIsNeverViewAll() {
        ChannelSession unbound = new ChannelSession();
        unbound.setId(1L);
        unbound.setUserId(null);

        commands.handle("/status", unbound);
        verify(taskService).summaryForViewer(isNull(), eq(false));
        // 没绑账号就该走"无归属"那一支，绝不能因为 userId 空而被当成全量
        verify(userMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("不带斜杠的话不算命令")
    void plainTextIsNotACommand() {
        assertFalse(commands.handle("帮我改个 bug", session).handled());
        assertFalse(commands.handle(null, session).handled());
        assertFalse(commands.handle("   ", session).handled());
    }

    @Test
    @DisplayName("/approvals 要说明去哪批，不能假装微信里能批")
    void approvalsPointsToWeb() {
        String r = commands.handle("/approvals", session).reply();
        assertTrue(r.contains("审批中心"), r);
        assertTrue(r.contains("过期"), "要说清不批的后果：" + r);
    }

    @Test
    @DisplayName("查库失败要如实说读不到，不能编")
    void dbFailureIsReportedHonestly() {
        when(agentMapper.selectAll()).thenThrow(new RuntimeException("Communications link failure"));
        String agents = commands.handle("/agents", session).reply();
        assertTrue(agents.contains("读不到 Agent 清单"), agents);

        when(taskService.summaryForViewer(any(), any(Boolean.class)))
                .thenThrow(new RuntimeException("Communications link failure"));
        String status = commands.handle("/status", session).reply();
        assertTrue(status.contains("读不到任务概况"), status);
    }

    @Test
    @DisplayName("命令名大小写不敏感")
    void commandNameIsCaseInsensitive() {
        when(agentMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE)));

        assertNotEquals(null, commands.handle("/HELP", session).reply());
        assertTrue(commands.handle("/HELP", session).reply().contains("/cancel"));
        assertTrue(commands.handle("/Agents", session).reply().contains("执行 Agent"));
        // 大小写不同也要认出来，不能掉进"没有这条命令"
        assertFalse(commands.handle("/AGENTS", session).reply().contains("没有 /"));
    }

    // ---------------- 桩件 ----------------

    private static AgentRegistry agent(Long id, String key, String name, String status) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(name);
        a.setStatus(status);
        a.setEnabled(true);
        a.setCurrentSessions(0);
        a.setMaxConcurrency(2);
        return a;
    }

    private static HubProject project(Long id, String no, String name, String path) {
        HubProject p = new HubProject();
        p.setId(id);
        p.setProjectNo(no);
        p.setName(name);
        p.setLocalPath(path);
        return p;
    }

    private static HubTask task(String no, String status, String title) {
        HubTask t = new HubTask();
        t.setTaskNo(no);
        t.setStatus(status);
        t.setTitle(title);
        t.setUserId(1L);
        return t;
    }
}
