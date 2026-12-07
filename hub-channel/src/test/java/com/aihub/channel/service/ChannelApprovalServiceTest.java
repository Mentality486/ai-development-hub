package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.common.ApprovalVoter;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import com.aihub.system.user.UserService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微信里的审批入口。
 *
 * <p><b>这组用例守的是三道门</b>：没绑账号不能批、没权限不能批、
 * 高风险要二次确认。三条都属于"缺陷状态下功能看起来完全正常"的类型 ——
 * 拦不住的时候，界面上的表现是"批成功了，任务继续跑"，没有任何异常信号。
 * 所以每条都要有独立用例，而不是只测一条 happy path。
 *
 * <p>还有一条专门的用例守「批准」这条更危险的路：{@code decide} 用一个布尔量
 * 分批准和驳回，写错方向的话（{@code approve ? reject : approve}）
 * 驳回会被记成批准，而这个错法在文案上完全看不出来。
 */
class ChannelApprovalServiceTest {

    /** 记录调用参数的假投票器。 */
    private static final class FakeVoter implements ApprovalVoter {
        String decidedNo;
        Boolean decidedApprove;
        String decidedOperator;
        String decidedNote;
        String failWith;
        Snapshot one;

        @Override
        public Snapshot view(String approvalNo) {
            return one;
        }

        @Override
        public List<Snapshot> pending(int limit) {
            return one == null ? List.of() : List.of(one);
        }

        @Override
        public String decide(String approvalNo, boolean approve, String operator, String note) {
            this.decidedNo = approvalNo;
            this.decidedApprove = approve;
            this.decidedOperator = operator;
            this.decidedNote = note;
            return failWith;
        }
    }

    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final UserService userService = mock(UserService.class);
    private final FakeVoter voter = new FakeVoter();

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ApprovalVoter> provider = mock(ObjectProvider.class);

    private ChannelApprovalService service;
    private ChannelSession session;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(provider.getIfAvailable()).thenReturn(voter);
        service = new ChannelApprovalService(provider, userMapper, userService);

        session = new ChannelSession();
        session.setId(2L);
        session.setUserId(1L);

        SysUser me = new SysUser();
        me.setId(1L);
        me.setUsername("admin");
        when(userMapper.selectById(anyLong())).thenReturn(me);
        when(userService.hasPermission(anyLong(), anyString())).thenReturn(true);

        voter.one = new ApprovalVoter.Snapshot("APR-10021", "允许 push 到 task 分支",
                "PUSH", "MEDIUM", "TASK-10130", "PENDING", "claude-code", "git push origin");
    }

    @Test
    @DisplayName("没绑账号的微信身份不能批")
    void unboundWechatCannotApprove() {
        session.setUserId(null);
        String r = service.decide("APR-10021", true, session);

        assertTrue(r.contains("还没绑定系统账号"), r);
        // 关键：不能只是拒绝，要说清怎么才能批 —— 否则人会反复试
        assertTrue(r.contains("绑"), "得告诉他怎么办：" + r);
        assertNull(voter.decidedNo, "没有绑定就不该把决定写下去");
    }

    @Test
    @DisplayName("没有 approval:decide 权限不能批")
    void lackingPermissionCannotApprove() {
        when(userService.hasPermission(anyLong(), eq("approval:decide"))).thenReturn(false);
        String r = service.decide("APR-10021", true, session);

        assertTrue(r.contains("没有审批权限"), r);
        assertNull(voter.decidedNo);
    }

    @Test
    @DisplayName("权限查不出来时按无权限处理，不能因为库抖动就放行")
    void permissionLookupFailureFailsClosed() {
        when(userService.hasPermission(anyLong(), anyString()))
                .thenThrow(new RuntimeException("Communications link failure"));
        String r = service.decide("APR-10021", true, session);

        assertTrue(r.contains("没有审批权限"), r);
        assertNull(voter.decidedNo, "查不到权限时必须拒绝，不能放行危险动作");
    }

    @Test
    @DisplayName("高风险第一次只回确认提示，不落库")
    void highRiskNeedsASecondRound() {
        voter.one = new ApprovalVoter.Snapshot("APR-10022", "在容器里执行数据库迁移",
                "DB_WRITE", "CRITICAL", "TASK-10131", "PENDING", "codex", "mvn flyway:migrate");

        String first = service.decide("APR-10022", true, session);
        assertTrue(first.contains("再确认一次"), first);
        assertTrue(first.contains("/approve APR-10022 确认"), "要给出能直接复制的写法：" + first);
        assertNull(voter.decidedNo, "第一次不能真的批");

        String second = service.decide("APR-10022 确认", true, session);
        assertTrue(second.contains("已批准"), second);
        assertEquals("APR-10022", voter.decidedNo);
        assertEquals(Boolean.TRUE, voter.decidedApprove);
        assertEquals("admin", voter.decidedOperator);
    }

    @Test
    @DisplayName("低风险不需要二次确认")
    void lowRiskGoesThroughDirectly() {
        voter.one = new ApprovalVoter.Snapshot("APR-10023", "改工作区里的一个文件",
                "OTHER", "LOW", "TASK-10132", "PENDING", "claude-code", null);

        String r = service.decide("APR-10023", true, session);
        assertTrue(r.contains("已批准"), r);
        assertEquals(Boolean.TRUE, voter.decidedApprove);
    }

    @Test
    @DisplayName("驳回必须走 reject，不能被记成批准")
    void rejectIsNotApproval() {
        String r = service.decide("APR-10021 这个改动不能推", false, session);

        assertTrue(r.contains("已驳回"), r);
        assertEquals(Boolean.FALSE, voter.decidedApprove, "驳回被记成批准是最坏的一种错");
        assertEquals("这个改动不能推", voter.decidedNote, "驳回理由要原样带下去");
    }

    @Test
    @DisplayName("失败原因原样复述，不重新编一句「操作失败」")
    void failureReasonIsPassedThrough() {
        voter.failWith = "这张审批单已超过时限自动失效。如仍需执行，请重新发起申请";
        String r = service.decide("APR-10021", true, session);

        assertEquals(voter.failWith, r, "审批模块给的原因本来就是给人看的，改写只会丢信息");
    }

    @Test
    @DisplayName("单号可以只写数字")
    void numberOnlyIsAccepted() {
        service.decide("10021", true, session);
        assertEquals("APR-10021", voter.decidedNo, "人常只记得数字，补前缀比让他重敲省事");
    }

    @Test
    @DisplayName("查不到单号要说没有，并指路")
    void unknownApprovalSaysSo() {
        voter.one = null;
        String r = service.decide("APR-99999", true, session);

        assertTrue(r.contains("没有 APR-99999"), r);
        assertTrue(r.contains("/approvals"), "要指路，否则人只能猜：" + r);
        assertNull(voter.decidedNo);
    }

    @Test
    @DisplayName("没给单号要说清格式")
    void missingNumberExplainsFormat() {
        String r = service.decide("  ", true, session);
        assertTrue(r.contains("/approve"), r);
        assertNull(voter.decidedNo);
    }

    @Test
    @DisplayName("待办清单为空时如实说没有")
    void emptyPendingIsHonest() {
        voter.one = null;
        assertEquals("现在没有等你点头的单子。", service.pending());
    }

    @Test
    @DisplayName("待办清单要带单号、影响面与下一步写法")
    void pendingShowsWhatIsNeeded() {
        String r = service.pending();

        assertTrue(r.contains("APR-10021"), r);
        assertTrue(r.contains("TASK-10130"), "要能对上任务：" + r);
        assertTrue(r.contains("影响面"), "要说清这事有多大：" + r);
        assertTrue(r.contains("/approve APR-10021"), "要给能直接复制的下一步：" + r);
        assertTrue(r.contains("/reject APR-10021"), r);
    }

    @Test
    @DisplayName("审批模块没装载时，批准要明确说不可用而不是假装成功")
    void missingVoterDoesNotPretend() {
        when(provider.getIfAvailable()).thenReturn(null);
        ChannelApprovalService bare = new ChannelApprovalService(provider, userMapper, userService);

        String r = bare.decide("APR-10021", true, session);
        assertTrue(r.contains("不可用"), r);
        assertFalse(r.contains("已批准"), "没有审批模块却说批准成功，Agent 会一直等：" + r);
    }

    @Test
    @DisplayName("审批模块没装载时，清单页不能抛异常")
    void missingVoterPendingIsSafe() {
        when(provider.getIfAvailable()).thenReturn(null);
        ChannelApprovalService bare = new ChannelApprovalService(provider, userMapper, userService);
        assertEquals("现在没有等你点头的单子。", bare.pending());
    }

    @Test
    @DisplayName("批准不需要权限前缀以外的东西就能被拦住：没登录用户时更要拦")
    void nullSessionIsRejected() {
        String r = service.decide("APR-10021", true, null);
        assertTrue(r.contains("还没绑定系统账号"), r);
        assertNull(voter.decidedNo);
        verify(userService, never()).hasPermission(any(), any());
    }
}
