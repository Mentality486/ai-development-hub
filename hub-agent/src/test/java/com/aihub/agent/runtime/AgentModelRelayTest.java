package com.aihub.agent.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型中转的模型解析规则。
 *
 * <p>这个测试盯着一个曾经真实存在的缺陷：模型是全局常量，三个 Agent 只能共用一个，
 * 页面上改不动也不生效。修复的关键就是"override 优先、否则回落全局默认"这条规则。
 */
class AgentModelRelayTest {

    private static ModelRelayProperties props(boolean enabled, String key, String model) {
        ModelRelayProperties p = new ModelRelayProperties();
        p.setEnabled(enabled);
        p.setApiKey(key);
        p.setAnthropicBaseUrl("https://api.deepseek.com/anthropic");
        p.setOpenaiBaseUrl("https://api.deepseek.com/v1");
        p.setModel(model);
        return p;
    }

    @Test
    @DisplayName("没有 override 时用全局默认模型")
    void fallsBackToDefaultModel() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        assertEquals("deepseek-flash", relay.resolveModel(null));
        assertEquals("deepseek-flash", relay.resolveModel(""));
        assertEquals("deepseek-flash", relay.resolveModel("   "));
    }

    @Test
    @DisplayName("指定了 override 就用 override，不被全局默认覆盖")
    void overrideWins() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        assertEquals("deepseek-v4-pro", relay.resolveModel("deepseek-v4-pro"));
        // 两端空白要吃掉，否则写进 config.toml 会出现带空格的非法模型名
        assertEquals("deepseek-v4-pro", relay.resolveModel("  deepseek-v4-pro  "));
    }

    @Test
    @DisplayName("没有 key 时中转不生效，避免把空 key 注入子进程导致 Agent 报认证失败")
    void inactiveWithoutApiKey() {
        assertFalse(new AgentModelRelay(props(true, "", "deepseek-flash")).active());
        assertFalse(new AgentModelRelay(props(true, null, "deepseek-flash")).active());
        assertFalse(new AgentModelRelay(props(false, "sk-test", "deepseek-flash")).active());
        assertTrue(new AgentModelRelay(props(true, "sk-test", "deepseek-flash")).active());
    }

    @Test
    @DisplayName("中转未生效时 prepare 返回空 env 并标记 relayed=false")
    void prepareReturnsEmptyWhenInactive() {
        AgentModelRelay relay = new AgentModelRelay(props(false, "", "deepseek-flash"));
        AgentModelRelay.Applied applied = relay.prepare("opencode", null);
        assertFalse(applied.relayed());
        assertNull(applied.model());
        assertTrue(applied.env().isEmpty());
    }

    @Test
    @DisplayName("未知 Agent 回落原生模式，不抛异常拖垮执行链路")
    void unknownAgentFallsBack() {
        AgentModelRelay relay = new AgentModelRelay(props(true, "sk-test", "deepseek-flash"));
        AgentModelRelay.Applied applied = relay.prepare("some-future-agent", null);
        assertFalse(applied.relayed());
        assertTrue(applied.env().isEmpty());
    }
}
