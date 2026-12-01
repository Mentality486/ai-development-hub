package com.aihub.task.dispatch;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 调度打分：硬规则优先于权重，且每个结论都要能解释。 */
class DispatchScorerTest {

    private static AgentRegistry agent(Long id, String key, String status, int cur, int max,
                                       int success, int fail) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(key);
        a.setStatus(status);
        a.setCurrentSessions(cur);
        a.setMaxConcurrency(max);
        a.setSuccessCount(success);
        a.setFailCount(fail);
        a.setEnabled(true);
        return a;
    }

    private static AgentCapability cap(Long agentId, String code, int weight) {
        AgentCapability c = new AgentCapability();
        c.setAgentId(agentId);
        c.setCapabilityCode(code);
        c.setCapabilityName(code);
        c.setWeight(weight);
        c.setSupported(true);
        return c;
    }

    @Test
    void 离线Agent永远不被选中_即使能力最高() {
        AgentRegistry offline = agent(1L, "claude-code", AgentStatus.OFFLINE, 0, 1, 100, 0);
        AgentRegistry online = agent(2L, "opencode", AgentStatus.ONLINE, 0, 2, 1, 1);
        Map<Long, List<AgentCapability>> caps = Map.of(
                1L, List.of(cap(1L, "JAVA_DEV", 100)),
                2L, List.of(cap(2L, "JAVA_DEV", 60)));

        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(offline, online), caps, com.aihub.task.entity.TaskType.CODE_CHANGE, null);

        assertEquals("opencode", ranked.get(0).agentKey(), "第一个必须是可用的那个");
        assertTrue(ranked.get(0).eligible());
        DispatchScorer.Candidate loser = ranked.stream()
                .filter(c -> c.agentKey().equals("claude-code")).findFirst().orElseThrow();
        assertFalse(loser.eligible());
        assertTrue(loser.reason().contains("离线"), "淘汰原因必须可读：" + loser.reason());
    }

    @Test
    void 满载Agent被淘汰() {
        AgentRegistry full = agent(1L, "codex", AgentStatus.ONLINE, 1, 1, 5, 0);
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(full), Map.of(1L, List.of(cap(1L, "BUGFIX", 90))),
                com.aihub.task.entity.TaskType.BUG_FIX, null);
        assertFalse(ranked.get(0).eligible());
        assertTrue(ranked.get(0).reason().contains("最大并发"));
    }

    @Test
    void 停用Agent被淘汰() {
        AgentRegistry a = agent(1L, "codex", AgentStatus.ONLINE, 0, 1, 5, 0);
        a.setEnabled(false);
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(a), Map.of(1L, List.of()), com.aihub.task.entity.TaskType.CODE_CHANGE, null);
        assertFalse(ranked.get(0).eligible());
        assertTrue(ranked.get(0).reason().contains("停用"));
    }

    @Test
    void 能力相同则成功率高的排前面() {
        AgentRegistry good = agent(1L, "claude-code", AgentStatus.ONLINE, 0, 1, 9, 1);
        AgentRegistry bad = agent(2L, "codex", AgentStatus.ONLINE, 0, 1, 1, 9);
        Map<Long, List<AgentCapability>> caps = Map.of(
                1L, List.of(cap(1L, "JAVA_DEV", 80)),
                2L, List.of(cap(2L, "JAVA_DEV", 80)));
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(good, bad), caps, com.aihub.task.entity.TaskType.CODE_CHANGE, null);
        assertEquals("claude-code", ranked.get(0).agentKey());
        assertTrue(ranked.get(0).score() > ranked.get(1).score());
    }

    @Test
    void 缺少该能力码的Agent得零分能力分() {
        AgentRegistry a = agent(1L, "opencode", AgentStatus.ONLINE, 0, 2, 0, 0);
        // 只声明了 TESTING，没声明 JAVA_DEV
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(a), Map.of(1L, List.of(cap(1L, "TESTING", 100))),
                com.aihub.task.entity.TaskType.CODE_CHANGE, null);
        assertTrue(ranked.get(0).detail().contains("JAVA_DEV) 0/100"),
                "缺能力应记 0 分而不是平均分：" + ranked.get(0).detail());
    }

    @Test
    void 用户偏好在候选实力接近时能决定胜负() {
        // 两者能力与成功率都接近，此时 12 分的偏好足以翻转排序
        AgentRegistry p = agent(1L, "claude-code", AgentStatus.ONLINE, 0, 1, 9, 1);
        AgentRegistry q = agent(2L, "codex", AgentStatus.ONLINE, 0, 1, 9, 1);
        Map<Long, List<AgentCapability>> caps = Map.of(
                1L, List.of(cap(1L, "JAVA_DEV", 50)),
                2L, List.of(cap(2L, "JAVA_DEV", 50)));
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(p, q), caps, com.aihub.task.entity.TaskType.CODE_CHANGE, "claude-code");
        assertEquals("claude-code", ranked.get(0).agentKey());
    }

    @Test
    void 用户偏好不能压制明显的可靠性差距() {
        // 这是刻意的设计取舍：偏好权重 12%（12 分）低于 50%→100% 的成功率差（12.5 分）。
        // 也就是说"我习惯用 claude"不会让系统把一个成功率只有一半的 Agent 排在
        // 稳定可用的 Agent 前面。偏好是倾向，不是覆盖。
        AgentRegistry p = agent(1L, "claude-code", AgentStatus.ONLINE, 0, 1, 5, 5);
        AgentRegistry q = agent(2L, "codex", AgentStatus.ONLINE, 0, 1, 5, 0);
        Map<Long, List<AgentCapability>> caps = Map.of(
                1L, List.of(cap(1L, "JAVA_DEV", 50)),
                2L, List.of(cap(2L, "JAVA_DEV", 50)));
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(p, q), caps, com.aihub.task.entity.TaskType.CODE_CHANGE, "claude-code");
        assertEquals("codex", ranked.get(0).agentKey(),
                "可靠性的差距应当压过用户偏好，否则偏好等于强制指定");
    }

    @Test
    void 偏好不能凌驾于可用性之上() {
        AgentRegistry p = agent(1L, "claude-code", AgentStatus.OFFLINE, 0, 1, 5, 0);
        AgentRegistry q = agent(2L, "codex", AgentStatus.ONLINE, 0, 1, 5, 0);
        Map<Long, List<AgentCapability>> caps = Map.of(
                1L, List.of(cap(1L, "JAVA_DEV", 50)),
                2L, List.of(cap(2L, "JAVA_DEV", 50)));
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(p, q), caps, com.aihub.task.entity.TaskType.CODE_CHANGE, "claude-code");
        assertFalse(ranked.stream().filter(c -> c.agentKey().equals("claude-code"))
                .findFirst().orElseThrow().eligible(), "偏好不能凌驾于可用性之上");
        assertEquals("codex", ranked.get(0).agentKey());
    }

    @Test
    void 解释文本包含权重与全部候选() {
        AgentRegistry a = agent(1L, "claude-code", AgentStatus.ONLINE, 0, 1, 5, 0);
        List<DispatchScorer.Candidate> ranked = DispatchScorer.score(
                List.of(a), Map.of(1L, List.of(cap(1L, "JAVA_DEV", 90))),
                com.aihub.task.entity.TaskType.CODE_CHANGE, null);
        String why = DispatchScorer.explain(ranked, ranked.get(0), null);
        assertTrue(why.contains("综合得分"));
        assertTrue(why.contains("能力匹配 40%"));
        assertTrue(why.contains("claude-code"));
    }

    @Test
    void 无历史数据时成功率给中位数() {
        AgentRegistry a = agent(1L, "codex", AgentStatus.ONLINE, 0, 1, 0, 0);
        assertEquals(0.6, DispatchScorer.successRate(a), 0.001);
    }
}
