package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.ApprovalVoter;
import com.aihub.common.AuditSink;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * 审批投票器的实现。
 *
 * <p>这层的职责很窄：把单号换成决定、把失败原因翻译成人话、留痕。
 * 但有两个地方错起来没有声响：
 * <ul>
 *   <li><b>批准与驳回写反</b> —— {@code approve ? reject : approve} 这种笔误，
 *       界面文案完全正常，后果是"人说驳回、系统真去推了代码"；</li>
 *   <li><b>审计挂在成功的分支里但用错动作码</b> —— 事后查日志时
 *       分不清哪些是放行、哪些是拦截。</li>
 * </ul>
 * 所以两条各有独立用例，不断言"调用了 approve"就完事。
 */
class ApprovalVoterImplTest {

    /** 只记录调用参数的假审计口。 */
    private static final class FakeSink implements AuditSink {
        final List<String> actions = new ArrayList<>();
        final List<String> summaries = new ArrayList<>();
        final List<String> details = new ArrayList<>();

        @Override
        public void denied(String action, String targetType, String targetId,
                           String summary, String detail) {
            actions.add("DENIED:" + action);
        }

        @Override
        public void ok(String action, String targetType, String targetId,
                       String summary, String detail) {
            actions.add(action);
            summaries.add(summary);
            details.add(detail);
        }

        @Override
        public boolean available() {
            return true;
        }
    }

    private final ApprovalMapper approvalMapper = mock(ApprovalMapper.class);
    private final ApprovalService approvalService = mock(ApprovalService.class);
    private final FakeSink sink = new FakeSink();

    @SuppressWarnings("unchecked")
    private final ObjectProvider<AuditSink> auditProvider = mock(ObjectProvider.class);

    private ApprovalVoterImpl voter;
    private Approval pending;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(auditProvider.getIfAvailable()).thenReturn(sink);
        voter = new ApprovalVoterImpl(approvalMapper, approvalService, auditProvider);

        pending = new Approval();
        pending.setId(41L);
        pending.setApprovalNo("APR-10021");
        pending.setTitle("允许 push 到 task 分支");
        pending.setRequestType(Approval.TYPE_PUSH);
        pending.setRiskLevel(Approval.RISK_HIGH);
        pending.setTaskNo("TASK-10130");
        pending.setStatus(Approval.STATUS_PENDING);
        pending.setRequester("claude-code");
        pending.setMatchedRule("git push");

        when(approvalMapper.selectByNo("APR-10021")).thenReturn(pending);
    }

    @Test
    @DisplayName("view 把库里那行翻成快照，八个字段都要对得上")
    void viewMapsEveryField() {
        ApprovalVoter.Snapshot s = voter.view("APR-10021");

        assertNotNull(s);
        assertEquals("APR-10021", s.approvalNo());
        assertEquals("允许 push 到 task 分支", s.title());
        assertEquals(Approval.TYPE_PUSH, s.requestType());
        assertEquals(Approval.RISK_HIGH, s.riskLevel());
        assertEquals("TASK-10130", s.taskNo());
        assertEquals(Approval.STATUS_PENDING, s.status());
        assertEquals("claude-code", s.requester());
        assertEquals("git push", s.matchedRule());
    }

    @Test
    @DisplayName("单号空或查不到都返回 null，不抛")
    void viewToleratesMissing() {
        assertNull(voter.view(null));
        assertNull(voter.view("   "));
        assertNull(voter.view("APR-99999"));
    }

    @Test
    @DisplayName("查库炸了也当查不到，别让整条微信消息处理链路跟着炸")
    void viewSwallowsDbFailure() {
        when(approvalMapper.selectByNo(anyString())).thenThrow(new RuntimeException("down"));
        assertNull(voter.view("APR-10021"));
    }

    @Test
    @DisplayName("pending 只拿待处理的，且默认最多 5 条")
    void pendingCapsAtFive() {
        List<Approval> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Approval a = new Approval();
            a.setId((long) i);
            a.setApprovalNo("APR-10" + (100 + i));
            a.setTitle("t" + i);
            many.add(a);
        }
        when(approvalMapper.selectPending()).thenReturn(many);

        assertEquals(5, voter.pending(0).size(), "0 要按默认 5 算");
        assertEquals(3, voter.pending(3).size());
        assertEquals(20, voter.pending(999).size(), "上限 20，否则一屏刷不完");
    }

    @Test
    @DisplayName("pending 查库炸了返回空，不让清单页崩")
    void pendingSwallowsDbFailure() {
        when(approvalMapper.selectPending()).thenThrow(new RuntimeException("down"));
        assertTrue(voter.pending(5).isEmpty());
    }

    @Test
    @DisplayName("批准走 approve，驳回走 reject —— 写反了这条会红")
    void approveAndRejectGoToDifferentMethods() {
        Approval approved = new Approval();
        approved.setApprovalNo("APR-10021");
        approved.setTitle("允许 push 到 task 分支");
        when(approvalService.approve(anyLong(), anyString(), any())).thenReturn(approved);

        assertNull(voter.decide("APR-10021", true, "admin", "看着没问题"));
        verify(approvalService).approve(eq(41L), eq("admin"), eq("看着没问题"));
        verify(approvalService, never()).reject(anyLong(), anyString(), any());

        Approval rejected = new Approval();
        rejected.setApprovalNo("APR-10021");
        rejected.setTitle("允许 push 到 task 分支");
        when(approvalService.reject(anyLong(), anyString(), any())).thenReturn(rejected);

        assertNull(voter.decide("APR-10021", false, "admin", "这个不能推"));
        verify(approvalService).reject(eq(41L), eq("admin"), eq("这个不能推"));
    }

    @Test
    @DisplayName("业务异常原样复述，不重拼一句「操作失败」")
    void businessFailureIsPassedThrough() {
        when(approvalService.approve(anyLong(), anyString(), any()))
                .thenThrow(new BusinessException(ErrorCode.PARAM_INVALID,
                        "这张审批单已经超过时限自动失效。如仍需执行，请重新发起申请"));

        String r = voter.decide("APR-10021", true, "admin", null);

        assertEquals("这张审批单已经超过时限自动失效。如仍需执行，请重新发起申请", r,
                "审批模块给的 message 本来就是写给人看的，改写只会丢信息");
    }

    @Test
    @DisplayName("没有这张单时说清是哪张、并指路")
    void unknownApprovalSaysWhichOne() {
        String r = voter.decide("APR-99999", true, "admin", null);

        assertTrue(r.contains("APR-99999"), r);
        assertTrue(r.contains("/approvals"), "要指路，否则人只能猜：" + r);
        verify(approvalService, never()).approve(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("没给单号时说清格式")
    void blankNumberExplainsFormat() {
        assertTrue(voter.decide("  ", true, "admin", null).contains("/approve"));
    }

    @Test
    @DisplayName("批准记 EXECUTE、驳回记 UPDATE，且 detail 里要写明来自微信")
    void auditRecordsWhereItCameFrom() {
        Approval done = new Approval();
        done.setApprovalNo("APR-10021");
        done.setTitle("允许 push 到 task 分支");
        when(approvalService.approve(anyLong(), anyString(), any())).thenReturn(done);

        voter.decide("APR-10021", true, "admin", "确认过");

        assertEquals(List.of(AuditSink.ACTION_EXECUTE), sink.actions,
                "批准是放行一个动作，语义上是 EXECUTE");
        assertTrue(sink.summaries.get(0).contains("APR-10021"), sink.summaries.get(0));
        assertTrue(sink.details.get(0).contains("来自微信"),
                "网页和微信都能批，只看 decided_by 分不出路径，而两条路风险不同："
                        + sink.details.get(0));
        assertTrue(sink.details.get(0).contains("admin"), sink.details.get(0));

        sink.actions.clear();
        when(approvalService.reject(anyLong(), anyString(), any())).thenReturn(done);
        voter.decide("APR-10021", false, "admin", "不行");
        assertEquals(List.of(AuditSink.ACTION_UPDATE), sink.actions);
    }

    @Test
    @DisplayName("审计炸了不能把已经生效的审批回滚，也不能把成功说成失败")
    void auditFailureDoesNotUndoTheDecision() {
        @SuppressWarnings("unchecked")
        ObjectProvider<AuditSink> broken = mock(ObjectProvider.class);
        when(broken.getIfAvailable()).thenThrow(new RuntimeException("audit down"));
        ApprovalVoterImpl v = new ApprovalVoterImpl(approvalMapper, approvalService, broken);

        Approval done = new Approval();
        done.setApprovalNo("APR-10021");
        done.setTitle("允许 push 到 task 分支");
        when(approvalService.approve(anyLong(), anyString(), any())).thenReturn(done);

        assertNull(v.decide("APR-10021", true, "admin", null),
                "决定已经落库了，审计写不进去不该让用户以为没批成再批一次");
    }
}
