package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalActionMapper;
import com.aihub.approval.mapper.ApprovalMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批单号生成。
 *
 * <p>这里钉的是一个<b>真实发生过的线上故障</b>：单号序列原本是进程内
 * {@code AtomicLong(0)}，每次重启都从头发 {@code APR-10001}，
 * 而库里已经有这张单子 → 撞 {@code uk_approval_no} 唯一键，
 * 建单直接返回"系统内部错误"。重启一次就复发一次。
 *
 * <p>所以下面的用例全部围绕"重启后能不能续上"和"算式有没有多加一个偏移量"，
 * 而不是只验"号是不是唯一的"—— 唯一性靠数据库唯一键就能保证，
 * 真正会出错的是续号与偏移。
 */
class ApprovalNoTest {

    private ApprovalService serviceWithMaxNo(Long dbMax) {
        ApprovalMapper mapper = mock(ApprovalMapper.class);
        ApprovalActionMapper actionMapper = mock(ApprovalActionMapper.class);
        when(mapper.selectMaxNo()).thenReturn(dbMax);
        when(mapper.selectByDedupKey(anyString())).thenReturn(null);
        when(mapper.insert(any(Approval.class))).thenReturn(1);
        return new ApprovalService(mapper, actionMapper);
    }

    private Approval request(ApprovalService svc) {
        return svc.request("EXECUTE", "测试单", "git push", "HIGH",
                null, "AGENT", "admin", null, null, null, null, null, 30);
    }

    @Test
    @DisplayName("空表时从 10001 开始")
    void startsFrom10001WhenEmpty() {
        ApprovalService svc = serviceWithMaxNo(null);
        Approval a = request(svc);
        assertNotNull(a.getApprovalNo());
        assertEquals("APR-10001", a.getApprovalNo());
    }

    @Test
    @DisplayName("重启后续上库里的最大号，不从头发")
    void continuesFromDbMax() {
        // 库里最大是 10001（完整单号数值，不是偏移量）。
        // 若实现里再加一次 10000，这里会变成 APR-20002 —— 正是要防的错。
        ApprovalService svc = serviceWithMaxNo(10001L);
        Approval a = request(svc);
        assertEquals("APR-10002", a.getApprovalNo(),
                "续号只能是 max+1；出现 20002 说明加了两次偏移量");
    }

    @Test
    @DisplayName("最大号跨过五位数也不回退")
    void keepsGrowingBeyondFiveDigits() {
        ApprovalService svc = serviceWithMaxNo(99999L);
        assertEquals("APR-100000", request(svc).getApprovalNo());
    }

    @Test
    @DisplayName("同一进程内连续建单递增，不重复")
    void incrementsWithinSameProcess() {
        ApprovalService svc = serviceWithMaxNo(10005L);
        List<String> nos = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            nos.add(request(svc).getApprovalNo());
        }
        assertEquals(List.of("APR-10006", "APR-10007", "APR-10008"), nos);
    }

    @Test
    @DisplayName("读库失败时退回时间戳，保证不撞已有号")
    void fallsBackToTimestampWhenDbUnavailable() {
        ApprovalMapper mapper = mock(ApprovalMapper.class);
        ApprovalActionMapper actionMapper = mock(ApprovalActionMapper.class);
        when(mapper.selectMaxNo()).thenThrow(new RuntimeException("数据库连不上"));
        when(mapper.selectByDedupKey(anyString())).thenReturn(null);
        when(mapper.insert(any(Approval.class))).thenReturn(1);

        ApprovalService svc = new ApprovalService(mapper, actionMapper);
        Approval a = request(svc);
        assertNotNull(a.getApprovalNo());
        // 时间戳兜底会给出一个远大于 10001 的号，不会撞库里已有的 10001
        long n = Long.parseLong(a.getApprovalNo().substring(4));
        org.junit.jupiter.api.Assertions.assertTrue(n > 10001,
                "兜底号 " + n + " 应该大于已有的 10001");
    }

    @Test
    @DisplayName("dedupKey 命中时直接复用旧单，不再生成新号")
    void reusesExistingApprovalByDedupKey() {
        ApprovalMapper mapper = mock(ApprovalMapper.class);
        ApprovalActionMapper actionMapper = mock(ApprovalActionMapper.class);
        Approval exist = new Approval();
        exist.setApprovalNo("APR-10001");
        exist.setStatus(Approval.STATUS_PENDING);
        when(mapper.selectByDedupKey("k1")).thenReturn(exist);
        when(mapper.selectMaxNo()).thenReturn(10001L);

        ApprovalService svc = new ApprovalService(mapper, actionMapper);
        Approval a = svc.request("EXECUTE", "测试单", "git push", "HIGH",
                null, "AGENT", "admin", null, null, null, null, "k1", 30);

        assertEquals("APR-10001", a.getApprovalNo());
        // 关键：命中去重时不能插新行，否则每次 Agent 重试都多一张单
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .insert(org.mockito.ArgumentMatchers.<Approval>any());
    }
}
