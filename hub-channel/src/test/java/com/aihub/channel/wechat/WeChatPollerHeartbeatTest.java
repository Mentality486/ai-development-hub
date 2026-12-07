package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.service.WeChatInboundService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;



import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 渠道心跳的回归测试。
 *
 * <p>以前 {@code last_heartbeat_at} 只在「扫码成功 / 退出登录 / token 失效」三个时刻被顺带写。
 * 也就是说：一条渠道只要连上过，心跳就永远停在那一刻，轮询线程之后转多久都不更新。
 * 页面因此显示「已连接 · 47 小时前」——用户无从判断微信到底还通不通，
 * 而运维看到这个数字的第一反应是"挂了"，实际它好好的。
 *
 * <p>反方向同样有害：如果每轮都无条件刷新，一条早已断开的渠道也会显示成刚刚还在线。
 * 所以只在一轮长轮询<i>完整跑完</i>之后才刷新。
 */
class WeChatPollerHeartbeatTest {

    private final ChannelCredentialMapper credentialMapper = mock(ChannelCredentialMapper.class);
    private final ChannelSessionMapper sessionMapper = mock(ChannelSessionMapper.class);
    private final HubChannelMapper channelMapper = mock(HubChannelMapper.class);

    private WeChatPoller newPoller() {
        return new WeChatPoller(credentialMapper, sessionMapper, channelMapper,
                mock(WeChatInboundService.class), mock(WeChatMediaDownloader.class));
    }

    private ChannelCredential cred(long channelId) {
        ChannelCredential c = new ChannelCredential();
        c.setId(2L);
        c.setChannelId(channelId);
        c.setEnabled(1);
        return c;
    }

    @Test
    @DisplayName("一轮跑完就把心跳写进渠道")
    void successfulRoundTouchesHeartbeat() {
        WeChatPoller poller = newPoller();

        ReflectionTestUtils.invokeMethod(poller, "touchHeartbeat", cred(1L));

        verify(channelMapper).touchHeartbeat(1L);
    }

    @Test
    @DisplayName("心跳写不进去也不能让轮询线程退出")
    void heartbeatFailureIsSwallowed() {
        WeChatPoller poller = newPoller();
        doThrow(new RuntimeException("db down")).when(channelMapper).touchHeartbeat(anyLong());

        // 心跳写失败只说明看板画不准，不说明微信不通了。
        // 让它抛出去的话，一条本来正常的轮询线程会就此死掉 ——
        // 那才是真的收不到消息。
        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(poller, "touchHeartbeat", cred(1L)));
    }

    @Test
    @DisplayName("构造时不碰数据库")
    void constructorTouchesNothing() {
        newPoller();

        verify(channelMapper, never()).touchHeartbeat(anyLong());
        verify(credentialMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("心跳刷新不能顺手改渠道状态")
    void heartbeatLeavesOtherFieldsAlone() {
        WeChatPoller poller = newPoller();

        ReflectionTestUtils.invokeMethod(poller, "touchHeartbeat", cred(1L));

        // touchHeartbeat 是独立的一条 UPDATE。如果它转而调 updateStatus，
        // 就会把一条 ERROR 的渠道无条件刷成 CONNECTED —— 而"连不上"这件事
        // 只有轮询失败那一侧知道，心跳没资格替它下结论。
        verify(channelMapper, never()).updateStatus(anyLong(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }
}
