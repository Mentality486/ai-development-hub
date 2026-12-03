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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code PUT /api/channel} 改的到底是不是"用户当前看的那个号"。
 *
 * <p>实测故障：多号之后前端传的是 {@code channelKey}，body 里只有
 * {@code {allowUnknown: 1}}，而接口只看 {@code req.getId()} —— 为 null 就
 * 落到 {@code selectDefault()}。于是用户点"测试"号上的开关，改的却是
 * "微信（小明）"那条：接口 200、toast 说"已开启"、紧接着刷新开关弹回关闭。
 *
 * <p>最坏的不是这个开关，而是同一段逻辑以后被复用来改网关地址、改归属 ——
 * 那些改动会安静地落到错误的号上。
 */
class ChannelUpdateTargetTest {

    private final HubChannelMapper channelMapper = mock(HubChannelMapper.class);

    private ChannelController controller() {
        return new ChannelController(
                channelMapper,
                mock(ChannelUserMapper.class),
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

    private HubChannel channel(long id, String key) {
        HubChannel c = new HubChannel();
        c.setId(id);
        c.setChannelKey(key);
        c.setAllowUnknown(0);
        return c;
    }

    @Test
    @DisplayName("只传 channelKey 时改的是那个号，不是默认号")
    void updatesByChannelKey() {
        HubChannel target = channel(9L, "wechat-2");
        HubChannel def = channel(1L, "wechat");
        when(channelMapper.selectByKey("wechat-2")).thenReturn(target);
        when(channelMapper.selectById(9L)).thenReturn(target);
        when(channelMapper.selectDefault()).thenReturn(def);

        HubChannel req = new HubChannel();
        req.setAllowUnknown(1);

        controller().update(req, "wechat-2");

        assertEquals(1, target.getAllowUnknown(), "目标号应当被改");
        // 默认号必须一动不动 —— 这才是用户看到"开关弹回去"的真正原因
        assertEquals(0, def.getAllowUnknown(), "默认号不能被顺手改掉");
        verify(channelMapper, never()).selectDefault();
    }

    @Test
    @DisplayName("带 id 时以 id 为准，channelKey 不能覆盖它")
    void idWinsOverChannelKey() {
        HubChannel byId = channel(9L, "wechat-2");
        when(channelMapper.selectById(9L)).thenReturn(byId);

        HubChannel req = new HubChannel();
        req.setId(9L);
        req.setAllowUnknown(1);

        controller().update(req, "wechat");

        assertEquals(1, byId.getAllowUnknown());
        verify(channelMapper, never()).selectByKey(any());
    }

    @Test
    @DisplayName("都不传才落到默认号（老调用路径不能坏）")
    void fallsBackToDefaultOnlyWithoutHints() {
        HubChannel def = channel(1L, "wechat");
        when(channelMapper.selectDefault()).thenReturn(def);
        when(channelMapper.selectById(1L)).thenReturn(def);

        HubChannel req = new HubChannel();
        req.setAllowUnknown(1);

        controller().update(req, null);

        assertEquals(1, def.getAllowUnknown());
    }

    @Test
    @DisplayName("channelKey 指向不存在的号时明确报错，不能静默改默认号")
    void unknownChannelKeyFails() {
        when(channelMapper.selectByKey("nope")).thenReturn(null);

        HubChannel req = new HubChannel();
        req.setAllowUnknown(1);

        BusinessException e = assertThrows(BusinessException.class,
                () -> controller().update(req, "nope"));
        assertEquals("渠道不存在", e.getMessage());
        verify(channelMapper, never()).selectDefault();
    }
}
