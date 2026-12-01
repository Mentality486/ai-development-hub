package com.aihub.agent.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 九状态判定的单元测试。这些规则直接决定调度器会不会把活派给一个用不了的 Agent。 */
class AgentStatusTest {

    @Test
    void onlyOnlineIsDispatchable() {
        assertTrue(AgentStatus.dispatchable(AgentStatus.ONLINE));
        // 已安装不等于能用
        assertFalse(AgentStatus.dispatchable(AgentStatus.INSTALLED));
        // 能握手不等于认证通过
        assertFalse(AgentStatus.dispatchable(AgentStatus.CONNECTABLE));
        assertFalse(AgentStatus.dispatchable(AgentStatus.UNAUTHENTICATED));
        // 忙碌不该接新活
        assertFalse(AgentStatus.dispatchable(AgentStatus.BUSY));
        assertFalse(AgentStatus.dispatchable(AgentStatus.OFFLINE));
        assertFalse(AgentStatus.dispatchable(AgentStatus.ERROR));
        assertFalse(AgentStatus.dispatchable(AgentStatus.UNSUPPORTED));
        assertFalse(AgentStatus.dispatchable(null));
        assertFalse(AgentStatus.dispatchable("SOME_UNKNOWN"));
    }

    @Test
    void statusConstantsAreDistinct() {
        var all = java.util.Set.of(
                AgentStatus.NOT_INSTALLED, AgentStatus.INSTALLED, AgentStatus.UNAUTHENTICATED,
                AgentStatus.CONNECTABLE, AgentStatus.ONLINE, AgentStatus.BUSY,
                AgentStatus.OFFLINE, AgentStatus.ERROR, AgentStatus.UNSUPPORTED);
        assertEquals(9, all.size(), "需求要求区分九种状态，不允许合并");
    }
}
