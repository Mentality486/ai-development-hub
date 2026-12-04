package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扫码确认那一刻，同一次登录**只能落一次库**。
 *
 * <p>为什么盯着这个：微信的 {@code get_qrcode_status} 是长轮询，单次请求实测挂住
 * 30.1 秒。前端以前用 {@code setInterval(…, 2000)}，2 秒发一次、每次 30 秒才回，
 * 30 秒内叠出十几个在途请求；用户扫码确认后它们几乎同时带着 {@code confirmed}
 * 返回，于是页面弹出好几个「登录成功」。
 *
 * <p>前端已改成 setTimeout 链（任一时刻只有一个在途），但后端不能依赖前端乖：
 * 两个标签页、手机加电脑同时开着、脚本直接打接口，都会造成并发。所以落库这一步
 * 必须用 CAS 挡住。
 *
 * <p><b>本类测的是真实现，不是复述一遍 CAS 语义</b>：直接并发调用
 * {@link WeChatLoginService#applyStatus}，断言 {@code credentialMapper.insert}
 * 只被调用一次。把 {@code pollLogin} 里的 CAS 删掉再跑，这些用例必须变红 ——
 * 否则这条测试就没有价值。
 */
class WeChatLoginPollConcurrencyTest {

    private HubChannelMapper channelMapper;
    private ChannelCredentialMapper credentialMapper;
    private WeChatLoginService service;

    @BeforeEach
    void setUp() {
        channelMapper = mock(HubChannelMapper.class);
        credentialMapper = mock(ChannelCredentialMapper.class);

        HubChannel ch = new HubChannel();
        ch.setId(1L);
        ch.setChannelKey("wechat");
        when(channelMapper.selectDefault()).thenReturn(ch);
        when(channelMapper.selectById(anyLong())).thenReturn(ch);

        // 首次登录：库里没有这个 bot，persist 会走 insert
        when(credentialMapper.selectByBotId(anyString())).thenReturn(null);
        // insert 后要能拿到回填的 id，否则 keepId 为 null、disableOthers 参数异常
        when(credentialMapper.insert(any(ChannelCredential.class))).thenAnswer(inv -> {
            ChannelCredential c = inv.getArgument(0);
            c.setId(100L);
            return 1;
        });
        when(credentialMapper.disableOthers(anyLong(), anyLong())).thenReturn(0);

        service = new WeChatLoginService(channelMapper, credentialMapper);
    }

    private WeChatLoginService.LoginSession newSession(String loginId) {
        return new WeChatLoginService.LoginSession(loginId, "qr-" + loginId, null, 1L);
    }

    /** 一条「微信说扫码已确认」的响应。 */
    private static ILinkTypes.QRStatusResponse confirmed() {
        return new ILinkTypes.QRStatusResponse(
                ILinkTypes.QRStatusResponse.STATUS_CONFIRMED,
                "tok-" + System.nanoTime(),
                "bot-new@im.bot",
                "https://ilinkai.weixin.qq.com",
                "user-1");
    }

    @Test
    @DisplayName("并发 16 个请求同时确认扫码，凭据只 insert 一次")
    void concurrentConfirmedInsertsOnlyOnce() throws Exception {
        WeChatLoginService.LoginSession s = newSession("L1");
        var r = confirmed();

        int threads = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    service.applyStatus(s, r);
                } catch (Throwable t) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "并发测试超时，说明有线程卡住了");

        assertEquals(0, errors.get(), "并发确认过程中不该有异常");
        // 核心断言：这就是"弹三个登录成功"背后的重复落库
        verify(credentialMapper, times(1)).insert(any(ChannelCredential.class));
        assertEquals(ILinkTypes.QRStatusResponse.STATUS_CONFIRMED, s.status);
    }

    @Test
    @DisplayName("哪怕串行连调三次，也只落一次库（幂等，不是只挡住了并发）")
    void repeatedConfirmedIsIdempotent() {
        WeChatLoginService.LoginSession s = newSession("L2");
        var r = confirmed();

        service.applyStatus(s, r);
        service.applyStatus(s, r);
        service.applyStatus(s, r);

        verify(credentialMapper, times(1)).insert(any(ChannelCredential.class));
    }

    @Test
    @DisplayName("落库抛异常后标志要放回来，下次轮询还能再试")
    void persistFailureReleasesFlag() {
        WeChatLoginService.LoginSession s = newSession("L3");

        when(credentialMapper.insert(any(ChannelCredential.class)))
                .thenThrow(new RuntimeException("数据库连接断了"));

        assertThrows(RuntimeException.class, () -> service.applyStatus(s, confirmed()));

        Object flag = ReflectionTestUtils.getField(s, "persisted");
        assertTrue(flag instanceof AtomicBoolean);
        assertFalse(((AtomicBoolean) flag).get(),
                "抛异常后标志必须归位，否则这次扫码永远不落库，用户重扫也救不回来");

        // 恢复后必须能成功 —— 这才能证明"下次还能再试"。
        // 先清掉计数：Mockito 在抛异常之前也会记下那次调用，不清的话
        // 下面 verify(times(1)) 会看到 2 次，把"重试成功"误报成"重复落库"。
        org.mockito.Mockito.clearInvocations(credentialMapper);
        when(credentialMapper.insert(any(ChannelCredential.class))).thenAnswer(inv -> {
            ((ChannelCredential) inv.getArgument(0)).setId(101L);
            return 1;
        });
        service.applyStatus(s, confirmed());
        verify(credentialMapper, times(1)).insert(any(ChannelCredential.class));
        assertEquals(ILinkTypes.QRStatusResponse.STATUS_CONFIRMED, s.status);
    }

    @Test
    @DisplayName("微信已确认但没给 bot_token（协议变了）时不能落库，状态要报错")
    void confirmedWithoutTokenIsError() {
        WeChatLoginService.LoginSession s = newSession("L4");
        var broken = new ILinkTypes.QRStatusResponse(
                ILinkTypes.QRStatusResponse.STATUS_CONFIRMED, null, "bot-x", null, null);

        service.applyStatus(s, broken);

        verify(credentialMapper, never()).insert(any(ChannelCredential.class));
        assertEquals("error", s.status, "缺 token 时状态必须明确报错，不能假装登录成功");
        assertTrue(String.valueOf(s.error).contains("bot_token"),
                "错误信息要指出缺的是什么，实际：" + s.error);
        // 标志被放回，允许后续重试
        Object flag = ReflectionTestUtils.getField(s, "persisted");
        assertFalse(((AtomicBoolean) flag).get());
    }

    @Test
    @DisplayName("过期状态不落库，也不该被判成 confirmed")
    void expiredIsNotPersisted() {
        WeChatLoginService.LoginSession s = newSession("L5");
        var expired = new ILinkTypes.QRStatusResponse(
                ILinkTypes.QRStatusResponse.STATUS_EXPIRED, null, null, null, null);

        service.applyStatus(s, expired);

        verify(credentialMapper, never()).insert(any(ChannelCredential.class));
        assertEquals(ILinkTypes.QRStatusResponse.STATUS_EXPIRED, s.status);
    }

    @Test
    @DisplayName("会话不存在时报错要说人话，不能返回空状态让前端一直转圈")
    void unknownLoginIdIsBusinessError() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.pollLogin("not-exists"));
        assertTrue(ex.getMessage().contains("重新发起登录"),
                "错误提示要告诉用户下一步做什么，实际是：" + ex.getMessage());
    }

    @Test
    @DisplayName("同一 bot 重复登录走 update 而不是 insert（否则 unique(bot_id) 会撞）")
    void existingBotIsUpdatedNotInserted() {
        WeChatLoginService.LoginSession s = newSession("L6");

        ChannelCredential exist = new ChannelCredential();
        exist.setId(9L);
        exist.setBotId("bot-new@im.bot");
        when(credentialMapper.selectByBotId("bot-new@im.bot")).thenReturn(exist);
        when(credentialMapper.updateById(any(ChannelCredential.class))).thenReturn(1);
        when(credentialMapper.updatePollProgress(anyLong(), any(), any())).thenReturn(1);

        service.applyStatus(s, confirmed());

        verify(credentialMapper, never()).insert(any(ChannelCredential.class));
        verify(credentialMapper, times(1)).updateById(any(ChannelCredential.class));
        // 停用别人时用的 keepId 必须是已存在那条的 id，不能是 null
        verify(credentialMapper, times(1)).disableOthers(1L, 9L);
    }

    @Test
    @DisplayName("没有可用渠道时判失败，不能往 null 渠道里写凭据")
    void noChannelIsError() {
        when(channelMapper.selectById(anyLong())).thenReturn(null);
        when(channelMapper.selectDefault()).thenReturn(null);

        WeChatLoginService.LoginSession s = newSession("L7");
        service.applyStatus(s, confirmed());

        assertEquals("error", s.status);
        assertTrue(String.valueOf(s.error).contains("渠道"),
                "提示要指向「微信连接」页去配渠道，实际：" + s.error);
        verify(credentialMapper, never()).insert(any(ChannelCredential.class));
    }
}
