package com.aihub.web.chat;

import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 网关口令的身份绑定。
 *
 * <p>这组用例守的是一条真实的越权路径：{@code /v1/chat/completions} 走共享口令、
 * 没有登录态，早先直接拿请求体里的 {@code user} 当记忆键 —— 填 {@code "admin"}
 * 就能让 admin 名下全部私有记忆进提示词（实测命中数逐条 +1），而且自动沉淀的
 * 记忆还会写进 admin 名下。身份现在只能来自部署配置，所以这里要确认：
 * 配置了就是那个人，没配就谁也不是，配错了也绝不猜一个。
 */
class GatewayIdentityTest {

    private static SysUser user(long id, String username) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername(username);
        return u;
    }

    @Test
    void resolvesConfiguredAccount() {
        SysUserMapper mapper = mock(SysUserMapper.class);
        when(mapper.selectActiveByUsername("lizhuozhuang")).thenReturn(user(5L, "lizhuozhuang"));

        GatewayIdentity gw = new GatewayIdentity(mapper, "lizhuozhuang");

        assertEquals(5L, gw.boundUserId());
        assertEquals("lizhuozhuang", gw.boundUserKey());
    }

    @Test
    void blankConfigMeansNoIdentity() {
        SysUserMapper mapper = mock(SysUserMapper.class);

        GatewayIdentity gw = new GatewayIdentity(mapper, "   ");

        assertNull(gw.boundUser());
        assertNull(gw.boundUserKey());
        assertNull(gw.boundUserId());
        // 没配就别去查库：查了也不会用，只是白跑一条 SQL
        verify(mapper, never()).selectActiveByUsername(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void missingAccountDegradesInsteadOfGuessing() {
        SysUserMapper mapper = mock(SysUserMapper.class);
        // 配的账号已被删除 / 停用
        when(mapper.selectActiveByUsername("ghost")).thenReturn(null);

        GatewayIdentity gw = new GatewayIdentity(mapper, "ghost");

        // 关键：不能退回到"随便找一个人"或系统兜底身份 ——
        // 那正好是这条接口原来出问题的方式（借到别人的记忆且不报错）
        assertNull(gw.boundUser());
        assertNull(gw.boundUserKey());
    }

    @Test
    void mapperFailureDegradesInsteadOfThrowing() {
        SysUserMapper mapper = mock(SysUserMapper.class);
        when(mapper.selectActiveByUsername("lizhuozhuang"))
                .thenThrow(new RuntimeException("数据库连不上"));

        GatewayIdentity gw = new GatewayIdentity(mapper, "lizhuozhuang");

        // 回话不能因为身份查不出来就整个失败；这时按未绑定处理即可
        assertNull(gw.boundUser());
    }

    @Test
    void doesNotReturnStaleIdentityAfterAccountRemoval() {
        SysUserMapper mapper = mock(SysUserMapper.class);
        when(mapper.selectActiveByUsername("gone"))
                .thenReturn(user(9L, "gone"))
                .thenReturn(null);

        GatewayIdentity gw = new GatewayIdentity(mapper, "gone");

        assertEquals(9L, gw.boundUserId());
        // 账号被删掉之后必须立刻失效，不能因为缓存继续以那个人身份说话
        assertNull(gw.boundUser());
    }
}
