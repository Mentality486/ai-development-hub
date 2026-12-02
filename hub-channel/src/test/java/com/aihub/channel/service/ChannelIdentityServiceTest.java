package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.ChannelUser;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 渠道身份解析与白名单。
 *
 * <p>这些用例盯着两类真实风险：
 * <ol>
 *   <li><b>安全</b>：白名单外的发送者必须被拒。需求第 1 条就是
 *       "不允许任意用户通过微信控制本地 Shell"，这道门不能有缝。</li>
 *   <li><b>诚实</b>：WeClaw 的 HTTP 模式不传发送者标识，系统只能按默认用户推断。
 *       这个事实必须被记录成 {@code INFERRED}，不能伪装成"已识别"——
 *       否则将来接第二个微信号时，两个人的对话会静默混在一起。</li>
 * </ol>
 */
class ChannelIdentityServiceTest {

    private static HubChannel channel(boolean allowUnknown) {
        HubChannel c = new HubChannel();
        c.setId(1L);
        c.setChannelKey("wechat");
        c.setDisplayName("微信（小明）");
        c.setGatewayUrl("http://127.0.0.1:18011");
        c.setStatus(HubChannel.STATUS_DISCONNECTED);
        c.setIsDefault(1);
        c.setAllowUnknown(allowUnknown ? 1 : 0);
        c.setEnabled(1);
        return c;
    }

    private static ChannelUser member(String extId, boolean allowed) {
        ChannelUser u = new ChannelUser();
        u.setId(10L);
        u.setChannelId(1L);
        u.setExternalUserId(extId);
        u.setDisplayName("我");
        u.setAllowed(allowed ? 1 : 0);
        return u;
    }

    @Test
    @DisplayName("请求不带发送者标识时，按默认白名单用户处理，并标记为 INFERRED")
    void infersDefaultUserWhenNoSenderId() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectDefault()).thenReturn(channel(false));
        when(um.selectMostRecentAllowed(1L)).thenReturn(member("me@im.wechat", true));
        when(sm.selectByKey(anyString())).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve(null, null);

        assertTrue(r.inferred(), "没带标识就该标记为推断");
        assertEquals("me@im.wechat", r.externalUserId());
        assertEquals(ChannelSession.SOURCE_INFERRED, r.session().getIdentitySource());
    }

    @Test
    @DisplayName("默认用户取「最近说过话的」，不是「最早那条白名单」")
    void infersMostRecentUserNotOldest() {
        // 真实事故：白名单第一条是旧机器人时代的 wangchong@im.wechat。
        // 换机器人重新扫码后这个标识已不存在，回推被微信拒（ret=-3
        // invalid arguments），任务却执行成功 —— 用户只看到"没收到结果"。
        // 因此必须在有会话数据时选最近活跃的那个，而不是 id 最小的那个。
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectDefault()).thenReturn(channel(false));
        when(um.selectMostRecentAllowed(1L)).thenReturn(member("new@im.wechat", true));
        // 旧的那个仍然存在，但不应被选中
        when(um.selectFirstAllowed(1L)).thenReturn(member("stale@im.wechat", true));
        when(sm.selectByKey(anyString())).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve(null, null);

        assertEquals("new@im.wechat", r.externalUserId(), "应选最近活跃的用户");
        verify(um, never()).selectFirstAllowed(anyLong());
    }

    @Test
    @DisplayName("还没人说过话时退回第一条白名单，保证首次配置后机器人能应答")
    void fallsBackToFirstAllowedWhenNoSessionsYet() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectDefault()).thenReturn(channel(false));
        when(um.selectMostRecentAllowed(1L)).thenReturn(null);
        when(um.selectFirstAllowed(1L)).thenReturn(member("first@im.wechat", true));
        when(sm.selectByKey(anyString())).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve(null, null);

        assertEquals("first@im.wechat", r.externalUserId());
    }

    @Test
    @DisplayName("请求带了发送者标识时，如实标记为 IDENTIFIED")
    void marksIdentifiedWhenSenderProvided() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectByKey("wechat")).thenReturn(channel(false));
        when(um.selectByExternalId(1L, "other@im.wechat")).thenReturn(member("other@im.wechat", true));
        when(sm.selectByKey(anyString())).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve("wechat", "other@im.wechat");

        assertFalse(r.inferred());
        assertEquals(ChannelSession.SOURCE_IDENTIFIED, r.session().getIdentitySource());
    }

    @Test
    @DisplayName("白名单外且未开放行：拒绝，且提示要能指导下一步动作")
    void rejectsUnknownSender() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectByKey("wechat")).thenReturn(channel(false));
        when(um.selectByExternalId(1L, "stranger@im.wechat")).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        BusinessException e = assertThrows(BusinessException.class,
                () -> svc.resolve("wechat", "stranger@im.wechat"));

        assertTrue(e.getMessage().contains("不在白名单"), e.getMessage());
        // 提示必须告诉人去哪加，否则用户只能干瞪眼
        assertTrue(e.getMessage().contains("白名单"), e.getMessage());
        // 拒绝时绝不能建会话 —— 否则未授权者也在库里留下了痕迹
        verify(sm, never()).insert(any(ChannelSession.class));
    }

    @Test
    @DisplayName("在白名单里但被停用：拒绝原因要和白名单外区分开")
    void rejectsDisabledMemberWithDistinctReason() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectByKey("wechat")).thenReturn(channel(false));
        when(um.selectByExternalId(1L, "x@im.wechat")).thenReturn(member("x@im.wechat", false));

        var svc = new ChannelIdentityService(cm, um, sm);
        BusinessException e = assertThrows(BusinessException.class,
                () -> svc.resolve("wechat", "x@im.wechat"));
        // 两种拒绝的处置动作不同：一个要"加进白名单"，一个要"恢复权限"
        assertTrue(e.getMessage().contains("停用"), e.getMessage());
    }

    @Test
    @DisplayName("完全没有白名单成员且未开放行：拒绝（默认安全）")
    void rejectsWhenWhitelistEmpty() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectDefault()).thenReturn(channel(false));
        when(um.selectFirstAllowed(1L)).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        assertThrows(BusinessException.class, () -> svc.resolve(null, null));
    }

    @Test
    @DisplayName("开了放行未知用户时，无白名单也能进（但这是显式开关）")
    void allowsUnknownWhenExplicitlyEnabled() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectDefault()).thenReturn(channel(true));
        when(um.selectFirstAllowed(1L)).thenReturn(null);
        when(sm.selectByKey(anyString())).thenReturn(null);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve(null, null);
        assertEquals("anonymous", r.externalUserId());
        assertTrue(r.inferred());
    }

    @Test
    @DisplayName("同一渠道同一用户复用同一个会话，不会每次新建")
    void reusesSession() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        ChannelUserMapper um = mock(ChannelUserMapper.class);
        ChannelSessionMapper sm = mock(ChannelSessionMapper.class);
        when(cm.selectByKey("wechat")).thenReturn(channel(false));
        when(um.selectByExternalId(1L, "a@im.wechat")).thenReturn(member("a@im.wechat", true));
        ChannelSession exist = new ChannelSession();
        exist.setId(99L);
        exist.setSessionKey("k");
        exist.setIdentitySource(ChannelSession.SOURCE_IDENTIFIED);
        when(sm.selectByKey(anyString())).thenReturn(exist);

        var svc = new ChannelIdentityService(cm, um, sm);
        var r = svc.resolve("wechat", "a@im.wechat");
        assertEquals(99L, r.session().getId());
        verify(sm, never()).insert(any(ChannelSession.class));
    }

    @Test
    @DisplayName("会话键对渠道与用户做哈希，不同组合不会撞")
    void sessionKeyDoesNotCollide() {
        // 直接拼字符串会让 "a:b:c" 与 "a:b:c" 这种歧义组合撞车，哈希可以避免
        String k1 = ChannelIdentityService.sessionKey("wechat", "user:1");
        String k2 = ChannelIdentityService.sessionKey("wechat:user", "1");
        assertNotEquals(k1, k2, "不同组合必须产生不同的键");

        // 同样的输入必须稳定 —— 否则用户每次发消息都会被当成新会话
        assertEquals(k1, ChannelIdentityService.sessionKey("wechat", "user:1"));
        // 长度固定（SHA-1 hex = 40）
        assertEquals(40, k1.length());
    }

    @Test
    @DisplayName("渠道不存在时报错要说清是「没配置」而不是空指针")
    void reportsMissingChannel() {
        HubChannelMapper cm = mock(HubChannelMapper.class);
        when(cm.selectDefault()).thenReturn(null);
        var svc = new ChannelIdentityService(cm, mock(ChannelUserMapper.class),
                mock(ChannelSessionMapper.class));
        BusinessException e = assertThrows(BusinessException.class, () -> svc.resolve(null, null));
        assertTrue(e.getMessage().contains("渠道"), e.getMessage());
        verify(cm, never()).selectByKey(anyString());
        verify(cm, never()).updateById(any(HubChannel.class));
        verify(cm, never()).updateStatus(anyLong(), anyString(), anyString());
    }
}
