package com.aihub.channel.service;

import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.system.llm.CommandService;
import com.aihub.system.mapper.SysUserMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.service.TaskDispatcher;
import com.aihub.task.service.TaskService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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
 * 微信里问"任务怎么样了"。
 *
 * <p><b>这组用例守的是两件事，两件都是体检报告里实测出来的缺陷。</b>
 *
 * <p>一是 <b>S2：斜杠命令是假的</b>。{@code detect} 对任何 {@code /} 开头的输入
 * 只返回一句 {@code QUERY("斜杠命令")}，然后一律走 {@code answerQuery} ——
 * 于是 {@code /help}、{@code /agents}、{@code /projects}、{@code /status}、
 * {@code /cancel TASK-10020} 五条返回一字不差。这里的
 * {@code slashCommandNeverReachesDetect} 就是钉住"命令不再经过那台只会回
 * QUERY 的机器"。
 *
 * <p>二是 <b>S3：查进度跨用户越权</b>。{@code answerQuery} 原来调
 * {@code taskService.list(null, 5)}，而 {@code list} 的 {@code userId == null}
 * 语义是"无登录态入口、代表整个中枢" —— 任何白名单用户问一句进度，
 * 都会看到<b>所有人</b>的任务标题。这里的断言大多是
 * "没有调用全量那个方法"，因为越权看得见（有输出），越界的范围看不见。
 */
class ChannelTaskRouterQueryTest {

    private final CommandService commandService = mock(CommandService.class);
    private final TaskService taskService = mock(TaskService.class);
    private final TaskDispatcher dispatcher = mock(TaskDispatcher.class);
    private final WorktreeService worktreeService = mock(WorktreeService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final ChannelCommands commands = mock(ChannelCommands.class);

    private ChannelTaskRouter router;
    private ChannelSession session;

    @BeforeEach
    void setUp() {
        router = new ChannelTaskRouter(commandService, taskService, dispatcher,
                worktreeService, projectMapper, agentMapper, sessionMapper, userMapper, commands);

        session = new ChannelSession();
        session.setId(2L);
        session.setUserId(1L);
        session.setSessionKey("ff6753b09bceb53e13e859facdcb2bf5181ce3e4");

        when(commandService.detect(anyString())).thenReturn(new CommandService.IntentResult(
                CommandService.Intent.QUERY, "命中状态词：任务", null));
        when(userMapper.selectById(anyLong())).thenReturn(null);
        when(projectMapper.selectActiveForUser(anyLong())).thenReturn(List.of());
        when(projectMapper.selectActive()).thenReturn(List.of());
        when(taskService.summaryForViewer(any(), anyBoolean())).thenReturn(Map.of(
                "total", 3, "running", 1, "today", 2, "byStatus", Map.of()));
        when(taskService.listForViewer(any(), anyInt(), any(), anyBoolean()))
                .thenReturn(List.of());
        when(commands.handle(anyString(), any()))
                .thenReturn(new ChannelCommands.Result(false, null));
    }

    @Test
    @DisplayName("斜杠命令不再经过 detect")
    void slashCommandNeverReachesDetect() {
        when(commands.handle(eq("/help"), any()))
                .thenReturn(new ChannelCommands.Result(true, "可用命令：/help /cancel"));

        ChannelTaskRouter.Routed r = router.route(session, "/help");

        assertTrue(r.reply().contains("/cancel"), r.reply());
        // 关键：detect 就是那台"任何斜杠都只回 QUERY"的机器，命令绝不能经过它
        verify(commandService, never()).detect(anyString());
    }

    @Test
    @DisplayName("命令不认识的斜杠仍然掉回普通查询")
    void unrecognizedSlashFallsThrough() {
        when(commands.handle(eq("/zzz"), any()))
                .thenReturn(new ChannelCommands.Result(false, null));

        router.route(session, "/zzz");

        verify(commandService).detect("/zzz");
    }

    @Test
    @DisplayName("普通文字仍然要过 detect")
    void plainTextStillGoesToDetect() {
        router.route(session, "任务怎么样了");
        verify(commandService).detect("任务怎么样了");
        verify(commands, never()).handle(anyString(), any());
    }

    @Test
    @DisplayName("问到具体任务号就答那一个，而不是通用概况")
    void queryWithTaskNoAnswersThatTask() {
        HubTask t = task("TASK-10020", TaskStatus.RUNNING, "订单模块重构");
        when(taskService.getByNo("TASK-10020")).thenReturn(t);

        String reply = router.route(session, "TASK-10020 现在什么状态？").reply();

        assertTrue(reply.contains("TASK-10020"), reply);
        assertTrue(reply.contains("订单模块重构"), reply);
        assertTrue(reply.contains("执行中"), "状态要翻成中文：" + reply);
        // 命中具体任务就不该再去拉一份概况（省一次查询，也不会两段话打架）
        verify(taskService, never()).summaryForViewer(any(), anyBoolean());
    }

    @Test
    @DisplayName("任务号大小写都认")
    void taskNoIsCaseInsensitive() {
        when(taskService.getByNo("TASK-10018"))
                .thenReturn(task("TASK-10018", TaskStatus.SUCCESS, "加个日志"));
        String reply = router.route(session, "task-10018 跑完了吗").reply();
        assertTrue(reply.contains("TASK-10018"), reply);
    }

    @Test
    @DisplayName("失败任务要带失败原因，不能只说失败")
    void failedTaskCarriesReason() {
        HubTask t = task("TASK-10017", TaskStatus.FAILED, "自动重试验证");
        t.setErrorMessage("编译验收未通过：[ERROR] COMPILATION ERROR");
        when(taskService.getByNo("TASK-10017")).thenReturn(t);

        String reply = router.route(session, "TASK-10017 为什么失败").reply();
        assertTrue(reply.contains("失败原因"), reply);
        assertTrue(reply.contains("COMPILATION ERROR"), reply);
    }

    @Test
    @DisplayName("别人的任务不答详情，但也不装作没有")
    void foreignTaskDetailIsRefused() {
        HubTask t = task("TASK-10001", TaskStatus.RUNNING, "别人的活");
        t.setUserId(9L);
        when(taskService.getByNo("TASK-10001")).thenReturn(t);

        String reply = router.route(session, "TASK-10001 到哪了").reply();

        assertTrue(reply.contains("不归你管"), reply);
        // 装作没有会让用户以为号记错了，反复试
        assertFalse(reply.contains("订单") , reply);
    }

    @Test
    @DisplayName("团队长能看别人的任务详情")
    void teamLeadSeesForeignTask() {
        com.aihub.system.entity.SysUser lead = new com.aihub.system.entity.SysUser();
        lead.setId(1L);
        lead.setTeamLead(true);
        when(userMapper.selectById(1L)).thenReturn(lead);

        HubTask t = task("TASK-10001", TaskStatus.RUNNING, "别人的活");
        t.setUserId(9L);
        when(taskService.getByNo("TASK-10001")).thenReturn(t);

        String reply = router.route(session, "TASK-10001 到哪了").reply();
        assertTrue(reply.contains("别人的活"), reply);
        assertFalse(reply.contains("不归你管"), reply);
    }

    @Test
    @DisplayName("无归属的历史任务谁都能看")
    void unboundTaskIsVisibleToEveryone() {
        HubTask t = task("TASK-10004", TaskStatus.FAILED, "改点东西");
        t.setUserId(null);
        when(taskService.getByNo("TASK-10004")).thenReturn(t);

        String reply = router.route(session, "TASK-10004 怎么样了").reply();
        assertTrue(reply.contains("改点东西"), reply);
    }

    @Test
    @DisplayName("号不存在时退回概况，不能报错")
    void unknownTaskNoFallsBackToSummary() {
        when(taskService.getByNo("TASK-99999"))
                .thenThrow(new com.aihub.common.BusinessException(
                        com.aihub.common.ErrorCode.TASK_NOT_FOUND));

        String reply = router.route(session, "TASK-99999 怎么样了").reply();
        assertTrue(reply.contains("任务概况"), reply);
        verify(taskService).summaryForViewer(eq(1L), anyBoolean());
    }

    @Test
    @DisplayName("概况按 viewer 口径算，不用全团队口径")
    void summaryIsScopedToViewer() {
        router.route(session, "任务怎么样了").reply();
        verify(taskService).summaryForViewer(eq(1L), anyBoolean());
        // summary() 是全团队口径（Web 首页用），微信里用它就泄露了别人的任务量
        verify(taskService, never()).summary();
    }

    @Test
    @DisplayName("最近任务列表按 viewer 口径取，不用全量")
    void recentListIsScopedToViewer() {
        router.route(session, "任务怎么样了");

        verify(taskService).listForViewer(isNull(), anyInt(), eq(1L), anyBoolean());
        // list(status, limit) 的 userId == null 语义是"代表整个中枢"→ 跨用户越权
        verify(taskService, never()).list(any(), anyInt());
    }

    @Test
    @DisplayName("没绑账号的人看不到任何人的任务，也不算团队长")
    void unboundViewerSeesNothing() {
        ChannelSession unbound = new ChannelSession();
        unbound.setId(1L);
        unbound.setUserId(null);
        unbound.setSessionKey("f5a8c0c5a7774e393b2bf7a9e30e4292b3b7bb61");

        router.route(unbound, "任务怎么样了");

        verify(taskService).summaryForViewer(isNull(), eq(false));
        verify(taskService).listForViewer(isNull(), anyInt(), isNull(), eq(false));
        verify(userMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("会话为 null 也不炸")
    void nullSessionIsSafe() {
        ChannelTaskRouter.Routed r = router.route(null, "任务怎么样了");
        assertTrue(r.reply() != null, "判不出来不该冷场");
    }

    // ---------------- 桩件 ----------------

    private static HubTask task(String no, String status, String title) {
        HubTask t = new HubTask();
        t.setTaskNo(no);
        t.setStatus(status);
        t.setTitle(title);
        t.setUserId(1L);
        return t;
    }
}
