package com.aihub.web.chat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关口令校验的判据测试。
 *
 * <p>重点是第一条：没配置时<b>必须拒绝</b>。修复前是反过来的（没配就放行），
 * 那正是这个接口向整个局域网敞开的原因。
 */
class GatewayTokenTest {

    @Test
    @DisplayName("没配置口令时一律拒绝 —— 这是从 fail-open 改过来的关键一条")
    void unconfiguredRejectsEverything() {
        GatewayToken t = new GatewayToken(null);
        assertFalse(t.configured());
        // 包括"传了空串"和"传了随便什么"，都不能过
        assertFalse(t.verify(null));
        assertFalse(t.verify(""));
        assertFalse(t.verify("anything"));

        GatewayToken blank = new GatewayToken("   ");
        assertFalse(blank.configured());
        assertFalse(blank.verify(""));
        assertFalse(blank.verify("whatever"));
    }

    @Test
    @DisplayName("配了就只认那一把")
    void configuredAcceptsOnlyExact() {
        GatewayToken t = new GatewayToken("abc123");
        assertTrue(t.configured());
        assertEquals(1, t.size());
        assertTrue(t.verify("abc123"));
        assertFalse(t.verify("abc124"));
        assertFalse(t.verify("abc12"));
        assertFalse(t.verify("ABC123"));
        assertFalse(t.verify(null));
        assertFalse(t.verify(""));
    }

    @Test
    @DisplayName("轮换期间旧新两把都能用")
    void rotationAcceptsBoth() {
        // 逗号分隔，第一把是新口令
        GatewayToken t = new GatewayToken("new-token,old-token");
        assertEquals(2, t.size());
        assertTrue(t.verify("new-token"));
        assertTrue(t.verify("old-token"), "旧口令在轮换期间必须还能用，否则改配置那一刻服务中断");
        assertFalse(t.verify("neither"));
    }

    @Test
    @DisplayName("空格和空项要被清掉，不能变成'空口令也能过'")
    void blanksInListAreDropped() {
        GatewayToken t = new GatewayToken(" a , ,b, ");
        assertEquals(2, t.size(), "逗号之间的空项不算一把口令");
        assertTrue(t.verify("a"));
        assertTrue(t.verify("b"));
        // 如果空项被保留，下面的空串就会通过 —— 那等于口令形同虚设
        assertFalse(t.verify(""));
    }

    @Test
    @DisplayName("提示只给前四位，不能泄露口令")
    void hintDoesNotLeak() {
        GatewayToken t = new GatewayToken("supersecrettoken");
        String h = t.hint();
        assertTrue(h.startsWith("supe"), h);
        assertFalse(h.contains("secret"), "提示里不能出现口令中段：" + h);
        assertEquals("(未配置)", new GatewayToken(null).hint());
        // 太短的口令干脆一个字符都不给
        assertEquals("****", new GatewayToken("abc").hint());
    }

    @Test
    @DisplayName("能从 X-Hub-Token 与 Bearer 两种方式取出口令")
    void extractFromBothHeaders() {
        assertEquals("t1", GatewayToken.extract("t1", null));
        assertEquals("t1", GatewayToken.extract(" t1 ", null));
        assertEquals("t2", GatewayToken.extract(null, "Bearer t2"));
        assertEquals("t2", GatewayToken.extract(null, "bearer t2"), "Bearer 前缀大小写不敏感");
        // X-Hub-Token 优先
        assertEquals("t1", GatewayToken.extract("t1", "Bearer t2"));
        // 都不是有效形式时返回 null，交给 verify 拒绝
        assertNull(GatewayToken.extract(null, null));
        assertNull(GatewayToken.extract("", ""));
        assertNull(GatewayToken.extract(null, "Basic abc"));
        assertNull(GatewayToken.extract(null, "Bearer "));
    }
}
