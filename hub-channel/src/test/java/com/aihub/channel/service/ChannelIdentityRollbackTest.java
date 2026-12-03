package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 白名单拒绝必须是「业务结果」，不是「故障」。
 *
 * <p>这个测试守的是一个很隐蔽的运行时行为：{@code ChannelIdentityService.resolveById}
 * 带 {@code @Transactional}，而它的调用方 {@code WeChatInboundService.handleWithNative}
 * 也带 —— 两者共用同一个物理事务。内层抛 {@link BusinessException} 时，外层虽然
 * {@code catch} 住并决定"回用户一句话、不落库"，但 Spring 已经在异常穿过内层代理
 * 边界时把事务标成 rollback-only，外层提交时必然抛：
 *
 * <pre>UnexpectedRollbackException: Transaction rolled back because it has been marked as rollback-only</pre>
 *
 * <p>实测现象：用户被拒之后，日志里看到的是"事务回滚"而不是"没权限"，
 * 于是一路去查事务配置、连接池、隔离级别 —— 全都正常，因为缺陷不在这里。
 *
 * <p>修法是 {@code @Transactional(noRollbackFor = BusinessException.class)}。
 * 下面的用例用反射把它钉住：改回普通 {@code @Transactional} 会立刻变红。
 */
class ChannelIdentityRollbackTest {

    private final HubChannelMapper channelMapper = mock(HubChannelMapper.class);
    private final ChannelUserMapper userMapper = mock(ChannelUserMapper.class);

    private ChannelIdentityService service() {
        return new ChannelIdentityService(
                channelMapper,
                userMapper,
                mock(ChannelSessionMapper.class));
    }

    private HubChannel channelWithoutUnknownAllowed() {
        HubChannel c = new HubChannel();
        c.setId(4L);
        c.setChannelKey("wechat-2");
        c.setAllowUnknown(0);
        return c;
    }

    @Test
    @DisplayName("resolveById：白名单拒绝时标了 noRollbackFor")
    void resolveByIdDoesNotRollBackOnRejection() throws Exception {
        var m = ChannelIdentityService.class.getMethod("resolveById", Long.class, String.class);
        var tx = m.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        assertTrue(tx != null, "resolveById 必须带 @Transactional");
        var noRollback = java.util.List.of(tx.noRollbackFor());
        assertTrue(noRollback.contains(BusinessException.class),
                "resolveById 必须声明 noRollbackFor = BusinessException.class，"
                        + "否则白名单拒绝会让外层事务一起回滚（实测表现是日志里只剩"
                        + "「Transaction rolled back because it has been marked as rollback-only」）");
    }

    @Test
    @DisplayName("resolve：白名单拒绝时也标了 noRollbackFor")
    void resolveDoesNotRollBackOnRejection() throws Exception {
        var m = ChannelIdentityService.class.getMethod("resolve", String.class, String.class);
        var tx = m.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        assertTrue(tx != null, "resolve 必须带 @Transactional");
        assertTrue(java.util.List.of(tx.noRollbackFor()).contains(BusinessException.class),
                "resolve 必须声明 noRollbackFor = BusinessException.class");
    }

    @Test
    @DisplayName("拒绝时抛的仍是 CHANNEL_UNAUTHORIZED，提示里带真实标识")
    void rejectionStillCarriesRealIdentity() {
        when(channelMapper.selectById(4L)).thenReturn(channelWithoutUnknownAllowed());
        when(userMapper.selectByExternalId(4L, "stranger@im.wechat")).thenReturn(null);

        BusinessException e = org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class,
                () -> service().resolveById(4L, "stranger@im.wechat"));

        assertEquals(ErrorCode.CHANNEL_UNAUTHORIZED.getCode(), e.getCode());
        // 标识必须出现在提示里 —— 这是用户唯一的获取途径：
        // 被拒的消息不会建会话，所以「会话」页里查不到
        assertTrue(e.getMessage().contains("stranger@im.wechat"), e.getMessage());
        assertTrue(e.getMessage().contains("白名单"), e.getMessage());
    }

    @Test
    @DisplayName("空标识被拒，不会静默降级成「未知用户」")
    void blankIdentityIsRejectedNotDowngraded() {
        when(channelMapper.selectById(4L)).thenReturn(channelWithoutUnknownAllowed());

        BusinessException e = org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class, () -> service().resolveById(4L, "  "));

        assertEquals(ErrorCode.CHANNEL_UNAUTHORIZED.getCode(), e.getCode());
        // 降级成"推断身份"会把协议层缺陷掩盖掉 —— 自研通道本应总有 from_user_id
        assertTrue(e.getMessage().contains("必须提供发送者标识"), e.getMessage());
    }
}
