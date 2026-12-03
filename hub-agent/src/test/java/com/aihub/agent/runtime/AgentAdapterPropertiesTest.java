package com.aihub.agent.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 适配规格的解析与默认值。
 *
 * <p>这组用例钉住的是"接入新 Agent 不用改代码"这条承诺：
 * <ul>
 *   <li>三个已知 Agent 不配置时行为与改造前完全一致（否则升级会静默改变现有部署）</li>
 *   <li>新 Agent 通过配置即可获得中转 + 认证探测</li>
 *   <li>配置写错（拼错 flavor、写了不存在的心法名）不会让整个系统起不来</li>
 * </ul>
 */
class AgentAdapterPropertiesTest {

    @Test
    @DisplayName("不配置时三个已知 Agent 的行为与改造前一致")
    void defaultsKeepExistingBehaviour() {
        AgentAdapterProperties p = new AgentAdapterProperties();

        assertEquals(RelayFlavor.CLAUDE, p.flavorOf("claude-code"));
        assertEquals(RelayFlavor.CODEX, p.flavorOf("codex"));
        assertEquals(RelayFlavor.OPENCODE, p.flavorOf("opencode"));

        assertEquals(AuthProbe.CLAUDE_JSON, p.authProbeOf("claude-code"));
        assertEquals(AuthProbe.CODEX_LOGIN, p.authProbeOf("codex"));
        assertEquals(AuthProbe.OPENCODE_AUTH_LIST, p.authProbeOf("opencode"));

        assertEquals("auth status --json", p.specOf("claude-code").getAuthCommand());
        assertEquals("login status", p.specOf("codex").getAuthCommand());
        assertEquals("auth list", p.specOf("opencode").getAuthCommand());
    }

    @Test
    @DisplayName("未声明的 Agent 返回空规格而不是 null")
    void unknownAgentGetsEmptySpec() {
        AgentAdapterProperties p = new AgentAdapterProperties();

        AgentAdapterProperties.Spec s = p.specOf("some-future-agent");
        assertNotNull(s, "调用方不该判空");
        assertEquals(RelayFlavor.NONE, p.flavorOf("some-future-agent"), "未知 Agent 应走原生模式");
        assertEquals(AuthProbe.NONE, p.authProbeOf("some-future-agent"));
        assertNotNull(s.getAuthCommand(), "空命令要用空串表示，不返回 null");
        assertTrue(s.getAuthCommand().isBlank(), "空串才表示'没有认证查询入口'");
    }

    @Test
    @DisplayName("null agentKey 不抛异常")
    void nullKeyIsSafe() {
        AgentAdapterProperties p = new AgentAdapterProperties();
        assertEquals(RelayFlavor.NONE, p.flavorOf(null));
        assertEquals(AuthProbe.NONE, p.authProbeOf(null));
        assertNotNull(p.specOf(null));
    }

    @Test
    @DisplayName("新增 Agent 只靠配置就能吃到中转与认证探测")
    void newAgentIsConfigurable() {
        AgentAdapterProperties p = new AgentAdapterProperties();
        Map<String, AgentAdapterProperties.Spec> m = new LinkedHashMap<>(p.getAdapters());

        AgentAdapterProperties.Spec spec = new AgentAdapterProperties.Spec();
        spec.setFlavor("CLAUDE");
        spec.setAuthCommand("whoami --json");
        spec.setAuthProbe("CLAUDE_JSON");
        spec.setAcpCommand("/usr/local/bin/newagent-acp");
        m.put("newagent", spec);
        p.setAdapters(m);

        assertEquals(RelayFlavor.CLAUDE, p.flavorOf("newagent"));
        assertEquals(AuthProbe.CLAUDE_JSON, p.authProbeOf("newagent"));
        assertEquals("/usr/local/bin/newagent-acp", p.specOf("newagent").getAcpCommand());
        // 原有三个不受影响
        assertEquals(RelayFlavor.CODEX, p.flavorOf("codex"));
    }

    @Test
    @DisplayName("flavor 大小写不敏感，拼错则回落 NONE 而不是抛异常")
    void flavorParsingIsForgiving() {
        assertEquals(RelayFlavor.CODEX, RelayFlavor.parse("codex"));
        assertEquals(RelayFlavor.CODEX, RelayFlavor.parse("  CoDeX  "));
        assertEquals(RelayFlavor.NONE, RelayFlavor.parse("no-such-flavor"));
        assertEquals(RelayFlavor.NONE, RelayFlavor.parse(null));
        assertEquals(RelayFlavor.NONE, RelayFlavor.parse(""));
    }

    @Test
    @DisplayName("authProbe 大小写不敏感，拼错则回落 NONE")
    void authProbeParsingIsForgiving() {
        assertEquals(AuthProbe.CODEX_LOGIN, AuthProbe.of("codex_login"));
        assertEquals(AuthProbe.OPENCODE_AUTH_LIST, AuthProbe.of("Opencode_Auth_List"));
        assertEquals(AuthProbe.NONE, AuthProbe.of("bogus"));
        assertEquals(AuthProbe.NONE, AuthProbe.of(null));
    }

    @Test
    @DisplayName("adapters 为 null 时不 NPE")
    void nullMapIsSafe() {
        AgentAdapterProperties p = new AgentAdapterProperties();
        p.setAdapters(null);
        assertEquals(RelayFlavor.NONE, p.flavorOf("codex"));
        assertNotNull(p.specOf("codex"));
    }

    @Test
    @DisplayName("acp-command 留空表示未指定，不是空字符串覆盖")
    void blankAcpCommandMeansUnset() {
        AgentAdapterProperties p = new AgentAdapterProperties();
        String cmd = p.specOf("claude-code").getAcpCommand();
        assertTrue(cmd == null || cmd.isBlank(), "内置项不该写死 ACP 命令，应沿用注册表里的记录");
    }

    @Test
    @DisplayName("只有写了大模型配置的 Agent 才被当成已配置")
    void onlyConfiguredAgentsAreCovered() {
        AgentAdapterProperties p = new AgentAdapterProperties();
        assertTrue(p.getAdapters().containsKey("claude-code"));
        assertFalse(p.getAdapters().containsKey("newagent"));
        // 这里刻意不用 assertNull：specOf 恒返回对象，未配置与否要看 map 本身
        assertNull(p.getAdapters().get("newagent"));
    }
}
