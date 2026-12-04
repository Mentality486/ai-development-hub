package com.aihub.agent.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 提示词里的 Agent 清单（体检 S5）。
 *
 * <p><b>这一段以前是硬编码的三行字</b>：
 * <pre>
 * - Claude Code：Java / Spring Boot 开发、复杂重构、代码阅读、架构分析
 * - Codex CLI：代码实现、Bug 修复、代码审查、自动化测试、逻辑验证
 * - OpenCode：辅助开发、多模型代码任务、代码分析
 * </pre>
 * 后果有三个，每个都在真实对话里出现过：
 * <ol>
 *   <li>Agent 离线 / 未认证时，小明照样说"我派给 Codex"，任务失败，用户以为系统坏了；</li>
 *   <li>用户在能力页把权重从 95 调到 20，提示词一个字不变 —— 改配置看不到效果；</li>
 *   <li>以后接第四个 Agent，提示词里永远不会出现它。</li>
 * </ol>
 * 所以这里钉的核心是一条：<b>提示词里的每一句关于 Agent 的话都必须来自库</b>。
 */
class AgentDigestImplTest {

    private final AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
    private final AgentCapabilityMapper capabilityMapper = mock(AgentCapabilityMapper.class);
    private final AgentDigestImpl digest = new AgentDigestImpl(registryMapper, capabilityMapper);

    private AgentRegistry agent(Long id, String key, String name, String status,
                                int cur, int max, int ok, int bad) {
        AgentRegistry a = new AgentRegistry();
        a.setId(id);
        a.setAgentKey(key);
        a.setDisplayName(name);
        a.setStatus(status);
        a.setCurrentSessions(cur);
        a.setMaxConcurrency(max);
        a.setSuccessCount(ok);
        a.setFailCount(bad);
        a.setEnabled(true);
        return a;
    }

    private AgentCapability cap(String code, String name, int weight, boolean supported) {
        AgentCapability c = new AgentCapability();
        c.setCapabilityCode(code);
        c.setCapabilityName(name);
        c.setWeight(weight);
        c.setSupported(supported);
        return c;
    }

    @Test
    @DisplayName("在线 Agent 的能力来自库，不是写死的那三行")
    void capabilitiesComeFromDb() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        when(capabilityMapper.selectByAgentId(1L)).thenReturn(List.of(
                cap("JAVA_DEV", "Java 开发", 95, true),
                cap("REFACTOR", "复杂重构", 92, true)));

        String text = digest.digest();

        assertTrue(text.contains("Claude Code"), "缺 Agent 名：" + text);
        assertTrue(text.contains("Java 开发"), "缺能力：" + text);
        assertTrue(text.contains("复杂重构"), "缺能力：" + text);
        assertTrue(text.contains("在线"), "缺中文状态：" + text);
    }

    @Test
    @DisplayName("离线 / 未认证要写进提示词 —— 不然小明会把活派过去再失败")
    void offlineStatusIsVisible() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(2L, "codex", "Codex CLI", AgentStatus.OFFLINE, 0, 2, 5, 5)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("离线"), "离线状态没写进去：" + text);
    }

    @Test
    @DisplayName("权重高者排前面 —— 排序本身就是调度倾向的表达")
    void higherWeightRanksFirst() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        // 故意乱序传入：排序逻辑不能依赖数据库的返回顺序
        when(capabilityMapper.selectByAgentId(1L)).thenReturn(List.of(
                cap("TESTING", "自动化测试", 80, true),
                cap("JAVA_DEV", "Java 开发", 95, true)));

        String text = digest.digest();

        assertTrue(text.indexOf("Java 开发") < text.indexOf("自动化测试"),
                "权重 95 的能力被排到了 80 后面：" + text);
    }

    @Test
    @DisplayName("用户在能力页关掉的能力不能出现在提示词里")
    void unsupportedCapabilityIsHidden() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        when(capabilityMapper.selectByAgentId(1L)).thenReturn(List.of(
                cap("JAVA_DEV", "Java 开发", 95, true),
                cap("MULTI_MODEL", "多模型任务", 90, false)));

        String text = digest.digest();

        assertTrue(text.contains("Java 开发"));
        // 用户明确关掉的，写进提示词等于推翻他的配置
        assertFalse(text.contains("多模型任务"), "把用户关掉的能力写进了提示词：" + text);
    }

    @Test
    @DisplayName("并发占用要写进去，模型才知道「要不要等」")
    void concurrencyIsVisible() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(3L, "opencode", "OpenCode", AgentStatus.BUSY, 1, 2, 8, 2)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("1/2"), "并发占用没写：" + text);
        assertTrue(text.contains("忙碌"), "忙状态没写：" + text);
    }

    @Test
    @DisplayName("一次都没跑过的 Agent 不写 0% 成功率 —— 那是误导")
    void noSuccessRateWithoutSamples() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 0, 0)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertFalse(text.contains("历史成功率"), "0 样本却写了成功率：" + text);
    }

    @Test
    @DisplayName("有 3 次以上样本才写成功率")
    void successRateWithEnoughSamples() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 8, 2)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("80%"), "成功率算错或没写：" + text);
    }

    @Test
    @DisplayName("停用的 Agent 不进可用清单，但要提一句「存在但被关了」")
    void disabledAgentIsMentionedButNotUsable() {
        AgentRegistry off = agent(4L, "codex", "Codex CLI", AgentStatus.ONLINE, 0, 2, 1, 1);
        off.setEnabled(false);
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2), off));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("不可用"), "没说明哪些不可用：" + text);
        assertTrue(text.contains("Codex CLI"), "停用的 Agent 名字丢了：" + text);
    }

    @Test
    @DisplayName("一个可用的都没有时，要明确说「没有可调度的 Agent」")
    void noUsableAgentSaysSo() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(2L, "codex", "Codex CLI", AgentStatus.NOT_INSTALLED, 0, 2, 0, 0)));

        String text = digest.digest();

        assertTrue(text.contains("没有"), "没告诉模型现在没有可用 Agent：" + text);
        assertTrue(text.contains("不要答应"), "缺「不要答应下来」的约束：" + text);
    }

    @Test
    @DisplayName("读不到 Agent 表时返回空串，绝不退回写死的清单")
    void dbFailureNeverFallsBackToHardcoded() {
        when(registryMapper.selectAll()).thenThrow(new RuntimeException("库挂了"));

        String text = digest.digest();

        // 退回硬编码清单就是本类要修的病根：假话比空白危险
        assertTrue(text.isEmpty(), "读不到时应当返回空串，实际：" + text);
    }

    @Test
    @DisplayName("读能力失败时按未配置处理，不假装它有那几项能力")
    void capabilityFailureSaysNotConfigured() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenThrow(new RuntimeException("能力表挂了"));

        String text = digest.digest();

        assertTrue(text.contains("能力画像未配置"), "应当如实说未配置：" + text);
    }

    @Test
    @DisplayName("从没登记过任何 Agent 时返回空串")
    void emptyRegistryReturnsEmpty() {
        when(registryMapper.selectAll()).thenReturn(List.of());

        assertTrue(digest.digest().isEmpty());
    }

    @Test
    @DisplayName("错误信息要带上，但别把整个堆栈塞进提示词")
    void lastErrorIsTruncated() {
        AgentRegistry bad = agent(1L, "claude-code", "Claude Code", AgentStatus.ERROR, 0, 2, 2, 8);
        bad.setLastError("握手超时：".repeat(100));
        when(registryMapper.selectAll()).thenReturn(List.of(bad));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("最近错误"), "错误没写进去：" + text);
        for (String line : text.lines().toList()) {
            assertTrue(line.length() < 200, "单行过长（堆栈没截断）：" + line.length());
        }
    }

    @Test
    @DisplayName("只在 ERROR/OFFLINE 时写最近错误 —— 恢复后不该继续挂着旧错")
    void staleErrorHiddenWhenHealthy() {
        AgentRegistry ok = agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 1);
        ok.setLastError("上一次连接失败");
        when(registryMapper.selectAll()).thenReturn(List.of(ok));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertFalse(text.contains("上一次连接失败"), "在线却还在提示旧错误：" + text);
    }

    @Test
    @DisplayName("能力太多只列权重最高的几条 —— 30 行能力会吃掉上下文")
    void capsAreLimited() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        List<AgentCapability> many = List.of(
                cap("C1", "能力一", 99, true), cap("C2", "能力二", 98, true),
                cap("C3", "能力三", 97, true), cap("C4", "能力四", 96, true),
                cap("C5", "能力五", 95, true), cap("C6", "能力六", 94, true));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(many);

        String text = digest.digest();

        assertTrue(text.contains("能力一"));
        assertFalse(text.contains("能力六"), "低权重能力没被截掉：" + text);
    }

    @Test
    @DisplayName("能力映射为空时不要 NPE")
    void nullCapabilityListIsSafe() {
        when(registryMapper.selectAll()).thenReturn(List.of(
                agent(1L, "claude-code", "Claude Code", AgentStatus.ONLINE, 0, 2, 10, 2)));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(null);

        String text = digest.digest();

        assertTrue(text.contains("能力画像未配置"), "null 能力列表没兜住：" + text);
    }

    @Test
    @DisplayName("显示名为空时退回 agentKey，不要输出「未命名 Agent」中的空串")
    void fallsBackToAgentKey() {
        AgentRegistry a = agent(1L, "claude-code", null, AgentStatus.ONLINE, 0, 2, 10, 2);
        when(registryMapper.selectAll()).thenReturn(List.of(a));
        when(capabilityMapper.selectByAgentId(anyLong())).thenReturn(List.of());

        String text = digest.digest();

        assertTrue(text.contains("claude-code"), "没有退回 agentKey：" + text);
    }

    @Test
    @DisplayName("整段清单读不到时，绝不能出现「Claude Code：Java / Spring Boot 开发」这类写死内容")
    void neverEmitsHardcodedCapabilityText() {
        when(registryMapper.selectAll()).thenReturn(List.of());

        String text = digest.digest();

        // 这条断言就是这次修复的验收线：写死清单是病根，不是兜底
        assertFalse(text.contains("Spring Boot 开发"), "硬编码能力又回来了：" + text);
    }
}
