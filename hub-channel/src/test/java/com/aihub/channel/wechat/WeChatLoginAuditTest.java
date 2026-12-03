package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.AuditSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扫码登录 / 退出登录必须留痕。
 *
 * <p>为什么单测盯着这个：这两件事在页面上看起来只是"连上了/断开了"，
 * 但它们决定了"一个真实微信号能不能往中枢送消息、能不能触发 Agent 执行"。
 * 出事之后如果审计表里查不到"谁在什么时候把哪个号接进来/踢出去"，
 * 就只能翻 journald 的普通日志，而那里没有操作人。
 */
class WeChatLoginAuditTest {

    private HubChannelMapper channelMapper;
    private ChannelCredentialMapper credentialMapper;
    private AuditSink sink;

    @BeforeEach
    void setUp() {
        channelMapper = mock(HubChannelMapper.class);
        credentialMapper = mock(ChannelCredentialMapper.class);
        sink = mock(AuditSink.class);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AuditSink> provider(AuditSink sink) {
        ObjectProvider<AuditSink> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(sink);
        return p;
    }

    private HubChannel channel() {
        HubChannel c = new HubChannel();
        c.setId(1L);
        c.setChannelKey("wechat");
        return c;
    }

    @Test
    @DisplayName("退出登录时记一条 LOGOUT，带上是哪个机器人")
    void logoutIsAudited() {
        HubChannel ch = channel();
        when(channelMapper.selectDefault()).thenReturn(ch);
        ChannelCredential cred = new ChannelCredential();
        cred.setId(2L);
        cred.setBotId("fb917be66672@im.bot");
        when(credentialMapper.selectByChannel(1L)).thenReturn(cred);

        new WeChatLoginService(channelMapper, credentialMapper, provider(sink)).logout(null);

        verify(sink).ok(eq(AuditSink.ACTION_LOGOUT), eq(AuditSink.TARGET_CHANNEL), eq("wechat"),
                contains("fb917be66672@im.bot"), anyString());
    }

    @Test
    @DisplayName("本来就没登录时点退出，也要记一条 —— 否则「点了没反应」无从解释")
    void logoutWithoutCredentialStillAudited() {
        when(channelMapper.selectDefault()).thenReturn(channel());
        when(credentialMapper.selectByChannel(1L)).thenReturn(null);

        new WeChatLoginService(channelMapper, credentialMapper, provider(sink)).logout(null);

        verify(sink).ok(eq(AuditSink.ACTION_LOGOUT), eq(AuditSink.TARGET_CHANNEL), eq("wechat"),
                contains("本来就没有凭据"), anyString());
    }

    @Test
    @DisplayName("没有装审计实现时（单测/独立运行）流程照走，不能 NPE")
    void missingAuditSinkIsSafe() {
        HubChannel ch = channel();
        when(channelMapper.selectDefault()).thenReturn(ch);
        ChannelCredential cred = new ChannelCredential();
        cred.setId(2L);
        cred.setBotId("fb917be66672@im.bot");
        when(credentialMapper.selectByChannel(1L)).thenReturn(cred);

        // provider 返回 null 即"没有这个 bean"。
        // 断言点是"状态照样被更新了"：审计是旁路，缺了它不能让登出本身失效。
        new WeChatLoginService(channelMapper, credentialMapper, provider(null)).logout(null);

        verify(credentialMapper).markExpired(eq(2L), anyString());
        verify(channelMapper).updateStatus(eq(1L), eq(HubChannel.STATUS_DISCONNECTED), anyString());
    }

    @Test
    @DisplayName("渠道不存在时什么都不做，也不该记审计（否则每次误点都刷一条噪音）")
    void unknownChannelIsSilent() {
        when(channelMapper.selectByKey("nope")).thenReturn(null);

        new WeChatLoginService(channelMapper, credentialMapper, provider(sink)).logout("nope");

        verify(sink, never()).ok(anyString(), anyString(), anyString(), anyString(), anyString());
    }
}
