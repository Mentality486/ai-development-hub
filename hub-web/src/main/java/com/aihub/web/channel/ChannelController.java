package com.aihub.web.channel;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.channel.service.ChannelSendService;
import com.aihub.channel.service.WeChatInboundService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.R;
import com.aihub.system.audit.entity.AuditLog;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 微信连接管理（对应需求"模块十 Web 管理后台"第 9 项：微信连接管理）。
 *
 * <p>这个页面要能回答三个问题，缺一不可：
 * <ol>
 *   <li><b>连得上吗</b> —— 网关地址、连通性、最近错误、最近心跳；</li>
 *   <li><b>谁能用</b> —— 白名单有哪些人、谁被停用了；</li>
 *   <li><b>聊了什么</b> —— 会话列表与消息回放。</li>
 * </ol>
 *
 * <p>第三点尤其重要：需求要求"不能把所有微信用户的对话放在同一个上下文中"，
 * 而 WeClaw 的 HTTP 模式恰恰不传发送者标识（见 docs/WeClaw协议核实报告.md）。
 * 所以这里必须把 {@code identitySource} 明确展示出来 ——
 * 让人一眼看到"这个会话的身份是推断的"，而不是等到串上下文才发现。
 */
@RestController
@RequestMapping("/api/channel")
public class ChannelController {

    private static final Logger log = LoggerFactory.getLogger(ChannelController.class);

    private final HubChannelMapper channelMapper;
    private final ChannelUserMapper channelUserMapper;
    private final ChannelSessionMapper sessionMapper;
    private final HubMessageMapper messageMapper;
    private final WeChatInboundService inboundService;
    /** 手动发消息用。 */
    private final ChannelSendService sendService;
    /** 自研通道的凭据表：判断"有没有登录"用。 */
    private final com.aihub.channel.mapper.ChannelCredentialMapper credentialMapper;
    /** 自研通道的轮询器：判断"是否在收消息"用。 */
    private final com.aihub.channel.wechat.WeChatPoller poller;
    private final com.aihub.system.audit.AuditService audit;

    public ChannelController(HubChannelMapper channelMapper,
                             ChannelUserMapper channelUserMapper,
                             ChannelSessionMapper sessionMapper,
                             HubMessageMapper messageMapper,
                             WeChatInboundService inboundService,
                             ChannelSendService sendService,
                             com.aihub.channel.mapper.ChannelCredentialMapper credentialMapper,
                             com.aihub.channel.wechat.WeChatPoller poller,
                             com.aihub.system.audit.AuditService audit) {
        this.channelMapper = channelMapper;
        this.channelUserMapper = channelUserMapper;
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.inboundService = inboundService;
        this.sendService = sendService;
        this.credentialMapper = credentialMapper;
        this.poller = poller;
        this.audit = audit;
    }

    /** 渠道总览：连接状态 + 白名单 + 会话，一个接口给全页面用。 */
    @GetMapping
    public R<Map<String, Object>> overview(@RequestParam(required = false) String channelKey) {
        Map<String, Object> ov = inboundService.overview(channelKey);
        // 顺带把"当前网关是否连得上"带上，页面不用再单独点一次
        ChannelSendService.HealthResult health = inboundService.checkGateway(channelKey);
        ov.put("gatewayReachable", health.reachable());
        ov.put("gatewayDetail", health.detail());
        return R.ok(ov);
    }

    /**
     * 连通性检查。
     *
     * <p><b>按通道类型分派</b>：自研模式下探 WeClaw 的 18011 毫无意义 ——
     * 那个端口根本不参与收发，探出"连不上"还会把错误写进 channel.last_error，
     * 页面上就变成一条吓人的红字，而系统其实好好的。
     * 这个坑实测踩过：切到自研后页面上仍挂着
     * "连不上 http://127.0.0.1:18011: ConnectException（WeClaw 未启动）"。
     */
    @PostMapping("/check")
    public R<Map<String, Object>> check(@RequestParam(required = false) String channelKey) {
        HubChannel c = channelKey == null || channelKey.isBlank()
                ? channelMapper.selectDefault() : channelMapper.selectByKey(channelKey);
        if (c == null) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY, "渠道未配置");
        }

        Map<String, Object> m = new LinkedHashMap<>();
        if (c.nativeTransport()) {
            // 自研通道：看"有没有凭据 + 轮询是否在跑"，而不是探外部网关
            var creds = credentialMapper.selectEnabled();
            boolean loggedIn = !creds.isEmpty();
            boolean polling = poller.isRunning();
            m.put("reachable", loggedIn && polling);
            if (!loggedIn) {
                m.put("detail", "尚未扫码登录。点「扫码登录」用微信扫一下即可");
            } else if (!polling) {
                m.put("detail", "已登录但轮询已停止，点「启动轮询」恢复收消息");
            } else {
                m.put("detail", "运行正常：已登录 " + creds.get(0).getBotId() + "，轮询进行中");
            }
            // 自研模式不写 last_error —— 那条字段是给网关模式用的，
            // 混用会让两条链路的错误互相覆盖，排障时看不出到底哪条出了问题
            channelMapper.updateStatus(c.getId(),
                    loggedIn && polling ? HubChannel.STATUS_CONNECTED : HubChannel.STATUS_DISCONNECTED,
                    null);
            return R.ok(m);
        }

        ChannelSendService.HealthResult h = inboundService.checkGateway(channelKey);
        m.put("reachable", h.reachable());
        m.put("detail", h.detail());
        channelMapper.updateStatus(c.getId(),
                h.reachable() ? HubChannel.STATUS_CONNECTED : HubChannel.STATUS_DISCONNECTED,
                h.reachable() ? null : h.detail());
        return R.ok(m);
    }

    /** 修改渠道配置（网关地址、是否允许未知用户等）。 */
    @PutMapping
    public R<HubChannel> update(@RequestBody HubChannel req) {
        HubChannel c = req.getId() != null ? channelMapper.selectById(req.getId()) : channelMapper.selectDefault();
        if (c == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "渠道不存在");
        }
        if (req.getDisplayName() != null) {
            c.setDisplayName(req.getDisplayName());
        }
        if (req.getGatewayUrl() != null) {
            c.setGatewayUrl(req.getGatewayUrl().trim());
        }
        if (req.getTokenEnv() != null) {
            c.setTokenEnv(req.getTokenEnv().trim());
        }
        if (req.getAllowUnknown() != null) {
            // 放行未知用户是危险开关，必须留痕
            log.warn("渠道 {} 的 allowUnknown 被改为 {}", c.getChannelKey(), req.getAllowUnknown());
            c.setAllowUnknown(req.getAllowUnknown());
        }
        channelMapper.updateById(c);
        return R.ok(channelMapper.selectById(c.getId()));
    }

    // ------------------------------------------------------------ 白名单

    @GetMapping("/users")
    public R<List<?>> users(@RequestParam(required = false) String channelKey) {
        HubChannel c = resolve(channelKey);
        return R.ok(channelUserMapper.selectByChannel(c.getId()));
    }

    /**
     * 加白名单。
     *
     * <p>注意：WeClaw 的 HTTP 模式不传发送者标识，所以"外部用户 ID"目前主要用于
     * 单账号自用时登记自己，以及将来网关升级后使用。页面上要说明这一点，
     * 否则用户会以为加了白名单就能自动识别所有人。
     */
    @PostMapping("/users")
    public R<Object> addUser(@RequestBody Map<String, Object> req,
                             @RequestParam(required = false) String channelKey) {
        HubChannel c = resolve(channelKey);
        String extId = str(req.get("externalUserId"));
        if (extId.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "外部用户 ID 不能为空。微信侧的标识形如 xxx@im.wechat");
        }
        var exist = channelUserMapper.selectByExternalId(c.getId(), extId);
        if (exist != null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "该用户已在白名单里：" + extId);
        }
        var u = new com.aihub.channel.entity.ChannelUser();
        u.setChannelId(c.getId());
        u.setExternalUserId(extId);
        u.setDisplayName(str(req.get("displayName")));
        u.setAllowed(1);
        u.setNote(str(req.get("note")));
        channelUserMapper.insert(u);
        log.info("白名单新增：渠道={} 用户={}", c.getChannelKey(), extId);
        // 加白名单 = 授权某个人可以通过微信驱动 AI 干活，这是权限变更，必须留痕
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_CHANNEL, c.getChannelKey(),
                "微信白名单新增 " + extId, "备注：" + str(req.get("note")));
        return R.ok(channelUserMapper.selectByChannel(c.getId()));
    }

    /** 停用/启用白名单成员（不删行，保留历史）。 */
    @PostMapping("/users/{id}/allowed")
    public R<Object> setAllowed(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        var u = channelUserMapper.selectById(id);
        if (u == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "白名单记录不存在");
        }
        Object v = req.get("allowed");
        u.setAllowed(Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v)) || "1".equals(String.valueOf(v)) ? 1 : 0);
        channelUserMapper.updateById(u);
        log.warn("白名单成员 {} 的 allowed 改为 {}", u.getExternalUserId(), u.getAllowed());
        // 停用白名单 = 切断某个人的控制权，属于权限变更。用 WARN 级别的措辞提醒这在审计里是敏感动作
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_CHANNEL, String.valueOf(u.getChannelId()),
                (u.getAllowed() != null && u.getAllowed() == 1 ? "启用" : "停用")
                        + "微信白名单成员 " + u.getExternalUserId());
        return R.ok(channelUserMapper.selectByChannel(u.getChannelId()));
    }

    @DeleteMapping("/users/{id}")
    public R<Object> deleteUser(@PathVariable Long id) {
        var u = channelUserMapper.selectById(id);
        if (u == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "白名单记录不存在");
        }
        channelUserMapper.deleteById(id);
        log.warn("白名单删除：{}", u.getExternalUserId());
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_CHANNEL, String.valueOf(u.getChannelId()),
                "删除微信白名单成员 " + u.getExternalUserId());
        return R.ok(channelUserMapper.selectByChannel(u.getChannelId()));
    }

    // ------------------------------------------------------------ 会话与消息

    @GetMapping("/sessions")
    public R<List<ChannelSession>> sessions(@RequestParam(required = false) String channelKey) {
        HubChannel c = resolve(channelKey);
        return R.ok(sessionMapper.selectByChannel(c.getId()));
    }

    /** 某会话的消息回放。 */
    @GetMapping("/sessions/{id}/messages")
    public R<List<HubMessage>> messages(@PathVariable Long id,
                                        @RequestParam(defaultValue = "100") int limit) {
        ChannelSession s = sessionMapper.selectById(id);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        List<HubMessage> list = messageMapper.selectRecent(id, Math.min(Math.max(limit, 1), 500));
        // selectRecent 是倒序（要拿最近的），展示要正序
        java.util.Collections.reverse(list);
        return R.ok(list);
    }

    /**
     * 手动发一条消息（排障与测试用）。
     *
     * <p>这条接口会真的往微信发消息，所以要求显式传 to —— 不允许"发给默认用户"
     * 这种含糊行为，避免误发给别人。
     */
    @PostMapping("/send")
    public R<Map<String, Object>> send(@RequestBody Map<String, Object> req,
                                       @RequestParam(required = false) String channelKey) {
        HubChannel c = resolve(channelKey);
        String to = str(req.get("to"));
        String text = str(req.get("text"));
        ChannelSendService.SendResult r = sendService.sendText(c, to, text);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", r.ok());
        m.put("queued", r.queued());
        m.put("reason", r.reason());
        return R.ok(m);
    }

    private HubChannel resolve(String channelKey) {
        HubChannel c = channelKey == null || channelKey.isBlank()
                ? channelMapper.selectDefault() : channelMapper.selectByKey(channelKey);
        if (c == null) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY, "渠道未配置");
        }
        return c;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
