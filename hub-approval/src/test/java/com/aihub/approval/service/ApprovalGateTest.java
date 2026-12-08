package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.aihub.agent.runtime.PermissionPolicy;
import com.aihub.agent.runtime.TrustLevel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * 审批闸门的三层策略。
 *
 * <p>核心要钉住一件事：<b>路径越界绝不能靠审批突破</b>。
 * 如果"批一下就能写到工作目录之外"，那工作区隔离形同虚设 ——
 * 审批是给"危险但合法"的操作开的口子，不是给越权开的口子。
 */
class ApprovalGateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ROOT = "/home/wangchong/ai-hub/worktrees/task-1";

    private JsonNode req(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    private ApprovalGate gate(ApprovalService svc) {
        return new ApprovalGate(svc, new PermissionPolicy());
    }

    /** 指定信任级别的闸门，用来钉住"档位不同、结论不同"。 */
    private ApprovalGate gate(ApprovalService svc, TrustLevel level) {
        return new ApprovalGate(svc, new PermissionPolicy(), agentKey -> level);
    }

    @Test
    @DisplayName("工作区内编辑直接放行，不产生审批单")
    void allowsNormalEdit() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        JsonNode params = req("""
                {"toolCall":{"kind":"edit","locations":[{"path":"%s/Calc.java"}]}}
                """.formatted(ROOT));

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertTrue(v.allowed());
        assertFalse(v.hardDenied());
        // 普通编辑不该建单 —— 建了就等于每个改动都要人批，根本没法用
        verify(svc, never()).request(anyString(), anyString(), any(), anyString(), any(),
                anyString(), any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("路径越界是硬拒绝，连审批单都不给建")
    void boundaryViolationIsHardDenied() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        JsonNode params = req("""
                {"toolCall":{"kind":"edit","locations":[{"path":"/etc/passwd"}]}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");
        assertFalse(v.allowed());
        assertTrue(v.hardDenied(), "路径越界必须是硬拒绝");
        assertTrue(v.reason().contains("工作目录之外"), v.reason());
        // 这条最关键：越界不能走审批流程，否则"批一下就允许写外面"，
        // 工作区隔离就白做了。
        verify(svc, never()).request(anyString(), anyString(), any(), anyString(), any(),
                anyString(), any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("git push 会建审批单并挂起，不是直接拒")
    void dangerousCommandNeedsApproval() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval pending = new Approval();
        pending.setApprovalNo("APR-10001");
        pending.setStatus(Approval.STATUS_PENDING);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(pending);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git push origin main"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");
        assertFalse(v.allowed());
        assertFalse(v.hardDenied(), "这不是硬拒绝，是可以走审批的");
        assertTrue(v.reason().contains("APR-10001"), v.reason());
        assertTrue(v.approval() != null);
        // 类型要判对：push 与普通危险命令在页面上分组不同
        verify(svc).request(eq(Approval.TYPE_PUSH), anyString(), any(), anyString(), any(),
                eq(Approval.REQUESTER_AGENT), eq("codex"), eq(100L), eq("TASK-1"),
                eq(1L), isNull(), anyString(), any());
    }

    @Test
    @DisplayName("同一张单之前批过了，重试时直接放行 —— 不让 Agent 白等一轮")
    void approvedBeforeMeansAllow() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval approved = new Approval();
        approved.setApprovalNo("APR-10002");
        approved.setStatus(Approval.STATUS_APPROVED);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(approved);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git push origin task/1"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");
        assertTrue(v.allowed());
        assertTrue(v.reason().contains("已获批准"), v.reason());
    }

    @Test
    @DisplayName("同一张单之前被驳回过，重试时仍然拒绝并说明")
    void rejectedBeforeMeansDeny() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval rejected = new Approval();
        rejected.setApprovalNo("APR-10003");
        rejected.setStatus(Approval.STATUS_REJECTED);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(rejected);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"mvn deploy"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");
        assertFalse(v.allowed());
        assertTrue(v.reason().contains("已驳回"), v.reason());
    }

    @Test
    @DisplayName("生产库操作归为 DB_WRITE，风险等级 CRITICAL")
    void classifiesDbWrite() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval pending = new Approval();
        pending.setStatus(Approval.STATUS_PENDING);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(pending);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"mysql -h 10.7.0.185 -u root -p pms_db"}}}
                """);
        gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");

        // 从 HIGH 提到 CRITICAL：等级现在跟"动作能不能撤回"绑，而不是跟关键字绑。
        // 往生产库写数据没有撤销键，和 push 主分支属于同一档 —— 之前按关键字猜测，
        // 于是 `mysqldump`（只导出）与 `mysql -e "delete ..."` 被打成同一个等级。
        verify(svc).request(eq(Approval.TYPE_DB_WRITE), anyString(), any(),
                eq(Approval.RISK_CRITICAL), any(), anyString(), any(), anyLong(), any(),
                anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("强制推送 / flushall 归为 CRITICAL —— 不可逆的操作要最高级告警")
    void criticalRiskForIrreversible() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval pending = new Approval();
        pending.setStatus(Approval.STATUS_PENDING);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(pending);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git push -f origin main"}}}
                """);
        gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");

        verify(svc).request(anyString(), anyString(), any(), eq(Approval.RISK_CRITICAL),
                any(), anyString(), any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("isBoundaryViolation 只认越界类措辞，不把普通拒绝也当硬拒绝")
    void boundaryDetection() {
        assertTrue(ApprovalGate.isBoundaryViolation("拒绝：目标路径在工作目录之外 /etc/passwd"));
        assertTrue(ApprovalGate.isBoundaryViolation("拒绝：删除/移动未提供可校验的路径"));
        assertFalse(ApprovalGate.isBoundaryViolation(
                "拒绝危险命令（命中规则 \"git push\"）：git push origin main"));
        assertFalse(ApprovalGate.isBoundaryViolation(null));
    }

    @Test
    @DisplayName("幂等键对同一执行+同一命令稳定，换执行会变")
    void dedupKeyStable() {
        String k1 = ApprovalService.dedupKey(1L, "git push origin main");
        String k2 = ApprovalService.dedupKey(1L, "git push origin main");
        org.junit.jupiter.api.Assertions.assertEquals(k1, k2, "同输入必须稳定，否则每次重试都建新单");
        org.junit.jupiter.api.Assertions.assertNotEquals(k1,
                ApprovalService.dedupKey(2L, "git push origin main"),
                "换一次执行应能重新申请");
        org.junit.jupiter.api.Assertions.assertNotEquals(k1,
                ApprovalService.dedupKey(1L, "git push origin other"),
                "不同命令不能撞键");
    }

    @Test
    @DisplayName("同一执行里的第二条请求并入已有单，不再建新单")
    void mergesIntoExistingSheetInSameRun() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval pending = new Approval();
        pending.setId(9L);
        pending.setApprovalNo("APR-10009");
        pending.setStatus(Approval.STATUS_PENDING);
        pending.setRiskLevel(Approval.RISK_HIGH);
        when(svc.findPendingByRun(eq(1L))).thenReturn(pending);
        when(svc.mergeInto(eq(9L), anyString(), anyString())).thenReturn(true);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"rm -rf build"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");

        assertFalse(v.allowed(), "仍然要等人批，只是不新开单");
        assertTrue(v.reason().contains("APR-10009"), v.reason());
        assertTrue(v.reason().contains("并入同一张单"), v.reason());
        verify(svc, never()).request(anyString(), anyString(), any(), anyString(), any(),
                anyString(), any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("比已有单更危险时另开一张，不许搭同一张单的顺风车")
    void doesNotMergeHigherRiskIntoLowerSheet() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval medium = new Approval();
        medium.setId(11L);
        medium.setApprovalNo("APR-10011");
        medium.setStatus(Approval.STATUS_PENDING);
        medium.setRiskLevel(Approval.RISK_MEDIUM);
        when(svc.findPendingByRun(eq(1L))).thenReturn(medium);

        Approval fresh = new Approval();
        fresh.setApprovalNo("APR-10012");
        fresh.setStatus(Approval.STATUS_PENDING);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(fresh);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"git push origin main"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");

        // 人看着那张写着"起个容器"的单点同意，不该顺手批出去一次 push。
        assertTrue(v.reason().contains("APR-10012"), v.reason());
        verify(svc, never()).mergeInto(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("并进去失败（单子刚被批掉）时退回建单，不能当成已放行")
    void fallsBackToNewSheetWhenMergeFails() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval stale = new Approval();
        stale.setId(10L);
        stale.setApprovalNo("APR-10010");
        stale.setStatus(Approval.STATUS_PENDING);
        when(svc.findPendingByRun(eq(1L))).thenReturn(stale);
        when(svc.mergeInto(eq(10L), anyString(), anyString())).thenReturn(false);

        Approval fresh = new Approval();
        fresh.setApprovalNo("APR-10011");
        fresh.setStatus(Approval.STATUS_PENDING);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(fresh);

        JsonNode params = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"rm -rf build"}}}
                """);

        var v = gate(svc).gate(params, ROOT, 1L, 100L, "TASK-1", "codex");

        assertFalse(v.allowed());
        assertTrue(v.reason().contains("APR-10011"), v.reason());
        verify(svc).request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("聚合键与幂等键是两件事：同规则不同命令的幂等键必须不同")
    void aggregationKeyIsNotDedupKey() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        Approval pending = new Approval();
        pending.setStatus(Approval.STATUS_PENDING);
        when(svc.findPendingByRun(any())).thenReturn(null);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any())).thenReturn(pending);

        // 用会真的进审批的两条命令（`rm -rf`），且它们命中同一档风险 ——
        // 换成 `docker compose ps` 就不进审批了（默认档放行本地基建），测不到幂等键。
        JsonNode a = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"rm -rf build"}}}
                """);
        JsonNode b = req("""
                {"toolCall":{"kind":"execute","rawInput":{"command":"rm -rf dist"}}}
                """);
        gate(svc).gate(a, ROOT, 1L, 100L, "TASK-1", "codex");
        gate(svc).gate(b, ROOT, 1L, 100L, "TASK-1", "codex");

        var keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(svc, org.mockito.Mockito.times(2)).request(anyString(), anyString(), any(),
                anyString(), any(), anyString(), any(), anyLong(), any(), anyLong(), any(),
                keys.capture(), any());
        var all = keys.getAllValues();
        org.junit.jupiter.api.Assertions.assertNotEquals(all.get(0), all.get(1),
                "同一个规则下的不同命令不能撞幂等键 —— 否则批了 ps 就等于批了 down");
    }

    @Test
    @DisplayName("状态中文名齐全，不出现「null」")
    void statusLabels() {
        org.junit.jupiter.api.Assertions.assertEquals("待审批", ApprovalService.label(Approval.STATUS_PENDING));
        org.junit.jupiter.api.Assertions.assertEquals("已批准", ApprovalService.label(Approval.STATUS_APPROVED));
        org.junit.jupiter.api.Assertions.assertEquals("已驳回", ApprovalService.label(Approval.STATUS_REJECTED));
        org.junit.jupiter.api.Assertions.assertEquals("已过期", ApprovalService.label(Approval.STATUS_EXPIRED));
        org.junit.jupiter.api.Assertions.assertEquals("已撤销", ApprovalService.label(Approval.STATUS_CANCELLED));
    }

    // ---- 信任级别：同一件事，档位不同结论必须不同 ----

    @Test
    @DisplayName("信任级 Agent 起本地容器不再建单")
    void trustedSkipsLocalInfraApproval() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"docker compose ps"}}}
                """.formatted(ROOT));

        var v = gate(svc, TrustLevel.TRUSTED).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertTrue(v.allowed());
        assertNull(v.approval());
        assertTrue(v.reason().contains("不需人工审批"));
        verify(svc, never()).request(anyString(), anyString(), any(), anyString(), any(),
                anyString(), any(), anyLong(), any(), anyLong(), any(), anyString(), any());
    }

    @Test
    @DisplayName("标准级 Agent 起本地容器不再建单，但记进放行原因")
    void standardSkipsLocalInfraApproval() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"docker compose ps"}}}
                """.formatted(ROOT));

        // 2026-12-08 放宽：一次"改个小 bug"会连带起容器、装依赖、快进合并，
        // 按旧规则每样各出一张单，人一天点十几张之后就不再读了。
        // 这类动作失败能重来（容器再起一次、依赖再装一次），代价是几分钟。
        var v = gate(svc, TrustLevel.STANDARD).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertTrue(v.allowed());
        assertNull(v.approval());
        assertTrue(v.reason().contains("不需人工审批"), v.reason());
    }

    @Test
    @DisplayName("严格级 Agent 起本地容器仍要人批")
    void strictStillAsksForLocalInfra() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        when(svc.findPendingByRun(anyLong())).thenReturn(null);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any()))
                .thenReturn(mock(Approval.class));
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"docker compose ps"}}}
                """.formatted(ROOT));

        var v = gate(svc, TrustLevel.STRICT).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertNotNull(v.approval());
    }

    @Test
    @DisplayName("再信任也不放行出仓库的动作")
    void trustedStillAsksForPush() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        when(svc.findPendingByRun(anyLong())).thenReturn(null);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any()))
                .thenReturn(mock(Approval.class));
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"git push origin main"}}}
                """.formatted(ROOT));

        // 信任级别只影响"本机环境"与"破坏性"两档；出仓库的动作一律要人批 ——
        // 那一步的后果不在本机，撤不回来。
        var v = gate(svc, TrustLevel.TRUSTED).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertNotNull(v.approval());
    }

    @Test
    @DisplayName("严格级 Agent 连装依赖也要人批")
    void strictAsksForDependencyInstall() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        when(svc.findPendingByRun(anyLong())).thenReturn(null);
        when(svc.request(anyString(), anyString(), any(), anyString(), any(), anyString(),
                any(), anyLong(), any(), anyLong(), any(), anyString(), any()))
                .thenReturn(mock(Approval.class));
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"pip install requests"}}}
                """.formatted(ROOT));

        var v = gate(svc, TrustLevel.STRICT).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertNotNull(v.approval());
    }

    @Test
    @DisplayName("工作区内的普通命令，任何档位都直接放行")
    void workspaceCommandAlwaysAllowed() throws Exception {
        ApprovalService svc = mock(ApprovalService.class);
        JsonNode params = req("""
                {"toolCall":{"kind":"execute","locations":[{"path":"%s"}],
                 "rawInput":{"command":"mvn -DskipTests compile"}}}
                """.formatted(ROOT));

        var v = gate(svc, TrustLevel.STRICT).gate(params, ROOT, 1L, 100L, "TASK-1", "claude-code");
        assertTrue(v.allowed());
        assertNull(v.approval());
    }
}
