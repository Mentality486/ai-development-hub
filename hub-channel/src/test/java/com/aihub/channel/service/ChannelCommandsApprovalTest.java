package com.aihub.channel.service;

import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.common.ApprovalVoter;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import com.aihub.system.user.UserService;
import com.aihub.task.service.TaskService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 微信入口里审批命令与命令分派的接线。
 *
 * <p>{@code ChannelApprovalService} 自己那 15 条用例已经守住了三道门，
 * 这里守的另外两件事：
 * <ul>
 *   <li><b>命令真的接上了</b> —— 门做得再严，{@code /approve} 落到
 *       {@code unknown()} 里就是一条死命令；</li>
 *   <li><b>没装载审批模块时也要说人话</b> —— 这是部署里最容易漏的一环
 *       （hub-channel 不依赖 hub-approval，bean 缺了只会让命令失效）。</li>
 * </ul>
 */
class ChannelCommandsApprovalTest {

    private final TaskService taskService = mock(TaskService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final AgentRegistryMapper agentMapper = mock(AgentRegistryMapper.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final UserService userService = mock(UserService.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ApprovalVoter> provider = mock(ObjectProvider.class);

    private ChannelSession session() {
        ChannelSession s = new ChannelSession();
        s.setId(2L);
        s.setUserId(1L);
        return s;
    }

    private ChannelCommands withApproval() {
        // 绑了账号的人：这三条用例测的是"命令有没有接上"，
        // 不是"权限拦不拦得住"（那在 ChannelApprovalServiceTest 里）。
        // 不桩用户的话会走到"绑到了不存在的账号"那条分支，命令确实被接走了，
        // 但断言里看不出接没接对。
        SysUser me = new SysUser();
        me.setId(1L);
        me.setUsername("admin");
        when(userMapper.selectById(anyLong())).thenReturn(me);
        when(userService.hasPermission(anyLong(), anyString())).thenReturn(true);
        when(provider.getIfAvailable()).thenReturn(ApprovalVoter.NONE);
        return new ChannelCommands(taskService, projectMapper, agentMapper, userMapper,
                new ChannelApprovalService(provider, userMapper, userService));
    }

    @Test
    @DisplayName("/approve 要被当成命令接走，不能落到「没这条命令」")
    void approveIsARecognizedCommand() {
        ChannelCommands.Result r = withApproval().handle("/approve APR-10001", session());

        assertTrue(r.handled(), "没接上的话用户会看到「没有 /approve 这条命令」");
        assertTrue(r.reply().contains("不可用") || r.reply().contains("APR-10001"), r.reply());
    }

    @Test
    @DisplayName("/reject 同样要接上")
    void rejectIsARecognizedCommand() {
        ChannelCommands.Result r = withApproval().handle("/reject APR-10001 不该推", session());

        assertTrue(r.handled());
        assertTrue(r.reply().contains("不可用") || r.reply().contains("APR-10001"), r.reply());
    }

    @Test
    @DisplayName("/help 要列出批和驳的用法，否则没人知道微信里能批")
    void helpMentionsApprove() {
        String r = withApproval().handle("/help", session()).reply();

        assertTrue(r.contains("/approve"), r);
        assertTrue(r.contains("/reject"), r);
        assertTrue(r.contains("确认"), "高风险要二次确认，得写进帮助里：" + r);
    }

    @Test
    @DisplayName("没装载审批模块时 /help 照常能用，不因为一条命令没后端就整页崩")
    void helpWorksWithoutApprovalModule() {
        ChannelCommands bare = new ChannelCommands(taskService, projectMapper, agentMapper, userMapper);
        String r = bare.handle("/help", session()).reply();

        assertTrue(r.contains("/help"), r);
        assertTrue(r.contains("/agents"), r);
    }

    @Test
    @DisplayName("没装载审批模块时 /approvals 仍要指向网页，不能空着")
    void approvalsStillPointsToWebWithoutModule() {
        ChannelCommands bare = new ChannelCommands(taskService, projectMapper, agentMapper, userMapper);
        String r = bare.handle("/approvals", session()).reply();

        assertTrue(r.contains("审批中心"), r);
        assertTrue(r.contains("过期"), "要说清不批的后果：" + r);
    }

    @Test
    @DisplayName("/approve 不带参数也要接走并说清格式，不能当成聊天")
    void approveWithoutArgumentIsStillHandled() {
        ChannelCommands.Result r = withApproval().handle("/approve", session());

        assertTrue(r.handled(), "空参数落到聊天里会被模型当成一句普通的话");
        assertTrue(r.reply().contains("/approve"), r.reply());
    }

    @Test
    @DisplayName("大写的 /APPROVE 也要认")
    void commandIsCaseInsensitive() {
        assertTrue(withApproval().handle("/APPROVE APR-10001", session()).handled());
    }
}
