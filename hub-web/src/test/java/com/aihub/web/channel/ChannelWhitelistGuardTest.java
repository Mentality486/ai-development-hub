package com.aihub.web.channel;

import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.channel.service.ChannelSendService;
import com.aihub.channel.service.WeChatInboundService;
import com.aihub.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 白名单入口的防呆：机器人自己的标识不能被当成"某个人的标识"加进去。
 *
 * <p>这是实测踩到的真实故障：用户在渠道页看到机器人 ID（形如 {@code xxx@im.bot}），
 * 就把它填进了白名单。结果白名单里躺着一条永远不会有消息来自它的记录，
 * 而他本人发消息一律被拒 —— 页面上却显示"白名单有 1 个人"，看起来配置没问题。
 *
 * <p>这类错误的代价是排查方向完全错位：人会去查轮询、查凭据、查网络，
 * 而真正的原因是那一行填错了。
 */
class ChannelWhitelistGuardTest {

    private final HubChannelMapper channelMapper = mock(HubChannelMapper.class);
    private final ChannelUserMapper userMapper = mock(ChannelUserMapper.class);

    private ChannelController controller() {
        return new ChannelController(
                channelMapper,
                userMapper,
                mock(ChannelSessionMapper.class),
                mock(HubMessageMapper.class),
                mock(WeChatInboundService.class),
                mock(ChannelSendService.class),
                mock(com.aihub.channel.mapper.ChannelCredentialMapper.class),
                mock(com.aihub.channel.wechat.WeChatPoller.class),
                mock(com.aihub.system.audit.AuditService.class),
                mock(com.aihub.system.mapper.SysUserMapper.class),
                mock(com.aihub.channel.service.ChannelRejectRecorder.class));
    }

    private HubChannel channel(String key) {
        HubChannel c = new HubChannel();
        c.setId(4L);
        c.setChannelKey(key);
        return c;
    }

    @Test
    @DisplayName("机器人 ID（@im.bot）被拒，且提示里说清该填什么")
    void rejectsBotId() {
        when(channelMapper.selectByKey("wechat-2")).thenReturn(channel("wechat-2"));

        BusinessException e = assertThrows(BusinessException.class, () ->
                controller().addUser(Map.of(
                        "externalUserId", "d5b9990202b6@im.bot",
                        "displayName", "李卓壮"), "wechat-2"));

        // 提示必须同时回答"为什么不行"和"那该填什么"，否则用户只会换个值再试一次
        assertTrue(e.getMessage().contains("机器人自己的标识"), e.getMessage());
        assertTrue(e.getMessage().contains("@im.wechat"), e.getMessage());
        // 被拦下就不该有任何写入
        verify(userMapper, never()).insert(any(com.aihub.channel.entity.ChannelUser.class));
    }

    @Test
    @DisplayName("人发消息用的 @im.wechat 标识正常通过")
    void acceptsHumanId() {
        when(channelMapper.selectByKey("wechat-2")).thenReturn(channel("wechat-2"));
        when(userMapper.selectByExternalId(4L, "o9cq806NXEvxYikyJBt32OXQo5oY@im.wechat"))
                .thenReturn(null);

        controller().addUser(Map.of(
                "externalUserId", "o9cq806NXEvxYikyJBt32OXQo5oY@im.wechat",
                "displayName", "李卓壮"), "wechat-2");

        verify(userMapper).insert(any(com.aihub.channel.entity.ChannelUser.class));
    }

    @Test
    @DisplayName("重复添加给出的是「已在白名单」，不是机器人提示")
    void duplicateStillSaysDuplicate() {
        when(channelMapper.selectByKey("wechat-2")).thenReturn(channel("wechat-2"));
        when(userMapper.selectByExternalId(4L, "a@im.wechat"))
                .thenReturn(new com.aihub.channel.entity.ChannelUser());
        when(userMapper.selectByExternalId(4L, "b@im.bot"))
                .thenReturn(new com.aihub.channel.entity.ChannelUser());

        // 顺序很重要：先判重再判机器人。两条同时成立时，说"已在白名单里"
        // 更容易理解 —— 用户看到机器人提示会以为自己填错了新的值
        BusinessException e = assertThrows(BusinessException.class, () ->
                controller().addUser(Map.of("externalUserId", "b@im.bot"), "wechat-2"));
        assertEquals("该用户已在白名单里：b@im.bot", e.getMessage());
    }
}
