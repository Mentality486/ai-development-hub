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
    /** 绑定时校验目标账号真实存在，免得挂上一个幽灵 id。 */
    private final com.aihub.system.mapper.SysUserMapper userMapper;
    /** 被拒消息：管理页面要从这里取"发消息那人的标识"。 */
    private final com.aihub.channel.service.ChannelRejectRecorder rejectRecorder;

    public ChannelController(HubChannelMapper channelMapper,
                             ChannelUserMapper channelUserMapper,
                             ChannelSessionMapper sessionMapper,
                             HubMessageMapper messageMapper,
                             WeChatInboundService inboundService,
                             ChannelSendService sendService,
                             com.aihub.channel.mapper.ChannelCredentialMapper credentialMapper,
                             com.aihub.channel.wechat.WeChatPoller poller,
                             com.aihub.system.audit.AuditService audit,
                             com.aihub.system.mapper.SysUserMapper userMapper,
                             com.aihub.channel.service.ChannelRejectRecorder rejectRecorder) {
        this.channelMapper = channelMapper;
        this.channelUserMapper = channelUserMapper;
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.inboundService = inboundService;
        this.sendService = sendService;
        this.credentialMapper = credentialMapper;
        this.poller = poller;
        this.audit = audit;
        this.userMapper = userMapper;
        this.rejectRecorder = rejectRecorder;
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
            // 自研通道：看"有没有凭据 + 轮询是否在跑"，而不是探外部网关。
            // 凭据要按渠道筛：多号之后 selectEnabled() 回的是全部号，
            // 拿它判断"这条渠道登录了没有"会让一个号登录后所有渠道都显示已连接。
            var creds = credentialMapper.selectEnabled().stream()
                    .filter(x -> c.getId().equals(x.getChannelId()))
                    .toList();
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

    /**
     * 修改渠道配置（网关地址、是否允许未知用户等）。
     *
     * <p>定位顺序：{@code id} &gt; {@code channelKey} &gt; 默认渠道。三个都要认，
     * 因为调用方来源不同 —— 老页面带 id，多号页面只有 channelKey（不同微信号
     * 对应不同渠道），脚本可能都不带就改默认那条。
     *
     * <p>{@code channelKey} 这一档不能少：前端多号页面传的 body 里只有
     * {@code {allowUnknown: 1}}，id 是 null，于是这里一直落到
     * {@code selectDefault()}，改的是"小明"那条，而用户当前看的是"测试"那条。
     * 结果就是开关点下去毫无反应 —— 接口返回 200、toast 报"已开启"，紧接着
     * 刷新又把开关弹回关闭，因为被读的那条压根没改。
     */
    @PutMapping
    public R<HubChannel> update(@RequestBody HubChannel req,
                                @RequestParam(required = false) String channelKey) {
        HubChannel c;
        if (req.getId() != null) {
            c = channelMapper.selectById(req.getId());
        } else if (channelKey != null && !channelKey.isBlank()) {
            c = channelMapper.selectByKey(channelKey.trim());
        } else {
            c = channelMapper.selectDefault();
        }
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

    // ------------------------------------------------------------ 多微信号管理

    /**
     * 所有微信渠道一览。
     *
     * <p>一个微信号 = 一条渠道。之前只有一条，所以页面直接展示"那一条"；
     * 多号之后必须能一眼看到"我登了几个号、各自归谁、哪个号断了"，
     * 否则排障时只能去数据库里翻。
     *
     * <p>凭据只给 {@code safeSummary()}（botId + 状态，不含 token），
     * 这个接口是给页面看的，不该把 token 带出去。
     */
    @GetMapping("/channels")
    public R<List<Map<String, Object>>> channels() {
        var all = channelMapper.selectAll();
        var enabledCreds = credentialMapper.selectEnabled();
        List<Map<String, Object>> out = new java.util.ArrayList<>(all.size());
        for (HubChannel c : all) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("channelKey", c.getChannelKey());
            m.put("displayName", c.getDisplayName());
            m.put("transport", c.getChannelTransport());
            m.put("status", c.getStatus());
            m.put("enabled", c.getEnabled());
            m.put("isDefault", c.defaultChannel());
            m.put("ownerUserId", c.getOwnerUserId());
            m.put("lastError", c.getLastError());
            m.put("lastHeartbeatAt", c.getLastHeartbeatAt());
            m.put("whitelistCount", channelUserMapper.selectByChannel(c.getId()).size());
            // 这一段刻意用 count 而不是把 summary 列表拼起来：
            // 页面要回答的是"这个号登着没有"，不是"登录了几次"
            var mine = enabledCreds.stream().filter(x -> c.getId().equals(x.getChannelId())).toList();
            m.put("loggedIn", !mine.isEmpty());
            m.put("botId", mine.isEmpty() ? null : mine.get(0).getBotId());
            m.put("lastPollAt", mine.isEmpty() ? null : mine.get(0).getLastPollAt());
            out.add(m);
        }
        return R.ok(out);
    }

    /**
     * 新建一个微信渠道（= 再登一个微信号）。
     *
     * <p>channelKey 必须唯一且稳定 —— 它是会话键、白名单、消息归属的组成部分，
     * 建好之后不该再改。所以这里不接受自定义 key，用 {@code wechat-N} 递增，
     * 让"这个号是第几个"一眼可读。
     */
    @PostMapping("/channels")
    public R<Map<String, Object>> createChannel(@RequestBody Map<String, Object> req) {
        String name = str(req.get("displayName"));
        if (name.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "给这个微信号起个名字吧，比如「客服号」。多个号时靠它区分");
        }
        var all = channelMapper.selectAll();
        int n = all.size() + 1;
        String key = "wechat-" + n;
        while (channelMapper.selectByKey(key) != null) {
            n++;
            key = "wechat-" + n;
        }
        HubChannel c = new HubChannel();
        c.setChannelKey(key);
        c.setDisplayName(name);
        c.setChannelType(HubChannel.TYPE_WECHAT);
        c.setStatus(HubChannel.STATUS_DISCONNECTED);
        // 新号一律自研直连：WeClaw 网关那条路已经不用了，
        // 默认成网关模式会让用户扫码后仍然收不到消息，且没有任何提示
        c.setTransport(HubChannel.TRANSPORT_NATIVE);
        c.setEnabled(1);
        // 不给 isDefault：默认渠道只能有一个，抢默认会让老页面指向新号
        c.setIsDefault(0);
        c.setAllowUnknown(0);
        Long owner = toLong(req.get("ownerUserId"));
        c.setOwnerUserId(owner);
        channelMapper.insert(c);
        log.info("新建微信渠道：{}（{}），归属账号={}", key, name, owner);
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_CHANNEL, key,
                "新建微信渠道 " + name + "（" + key + "）" + (owner == null ? "" : "，归属账号 " + owner));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("channelKey", c.getChannelKey());
        m.put("displayName", c.getDisplayName());
        return R.ok(m);
    }

    /** 改渠道归属人（传 null 收回成无主，靠默认渠道兜底）。 */
    @PostMapping("/channels/{id}/owner")
    public R<Map<String, Object>> setOwner(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        HubChannel c = channelMapper.selectById(id);
        if (c == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "渠道不存在");
        }
        Long owner = toLong(req.get("ownerUserId"));
        channelMapper.updateOwner(id, owner);
        log.warn("渠道 {} 的归属账号改为 {}", c.getChannelKey(), owner);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_CHANNEL, c.getChannelKey(),
                (owner == null ? "渠道收回成无主：" : "渠道归属账号 " + owner + "：") + c.getChannelKey());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("ownerUserId", owner);
        return R.ok(m);
    }

    /** 停用/启用一条渠道（停用后不轮询、不收消息，但保留凭据与历史）。 */
    @PostMapping("/channels/{id}/enabled")
    public R<Map<String, Object>> setChannelEnabled(@PathVariable Long id,
                                                    @RequestBody Map<String, Object> req) {
        HubChannel c = channelMapper.selectById(id);
        if (c == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "渠道不存在");
        }
        Object v = req.get("enabled");
        boolean on = Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v)) || "1".equals(String.valueOf(v));
        c.setEnabled(on ? 1 : 0);
        channelMapper.updateById(c);
        log.warn("渠道 {} 的 enabled 改为 {}", c.getChannelKey(), on);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_CHANNEL, c.getChannelKey(),
                (on ? "启用" : "停用") + "微信渠道 " + c.getDisplayName());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("enabled", on);
        return R.ok(m);
    }

    // ------------------------------------------------------------ 白名单

    @GetMapping("/users")
    public R<List<?>> users(@RequestParam(required = false) String channelKey) {
        HubChannel c = resolve(channelKey);
        return R.ok(channelUserMapper.selectByChannel(c.getId()));
    }

    /**
     * 最近被白名单拒掉的来信 —— 管理员从这里取"发消息那人的标识"。
     *
     * <p>这是唯一能看到那个标识的地方：拒绝发生在建会话之前，被拒的消息
     * 不进 {@code hub_message}，所以「会话」页里查不到。之前的页面提示让人
     * 去「会话」里找，那条路根本走不通。
     */
    @GetMapping("/rejects")
    public R<List<?>> rejects(@RequestParam(required = false) String channelKey,
                              @RequestParam(defaultValue = "20") int limit) {
        HubChannel c = resolve(channelKey);
        return R.ok(rejectRecorder.recent(c.getId(), limit));
    }

    /** 清掉被拒记录（处理完了手动清，或整批清）。 */
    @DeleteMapping("/rejects")
    public R<Integer> clearRejects(@RequestParam(required = false) String channelKey,
                                   @RequestParam(required = false) String externalUserId) {
        HubChannel c = resolve(channelKey);
        int n = externalUserId == null || externalUserId.isBlank()
                ? rejectRecorder.clear(c.getId())
                : rejectRecorder.forget(c.getId(), externalUserId);
        log.info("清理被拒记录：渠道={} 目标={} 条数={}", c.getChannelKey(),
                externalUserId == null ? "全部" : externalUserId, n);
        return R.ok(n);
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
        // 拦掉"把机器人自己加进白名单"。
        //
        // 这是实测踩到的：用户看到渠道页上显示机器人 ID（形如 xxx@im.bot），
        // 就把它当成"自己的标识"填了进来，于是白名单里有一条永远不会有消息
        // 来自它的记录，而他本人发消息一律被拒 —— 页面上看"白名单有 1 个人"，
        // 实际谁也用不了。人发消息时标识是 @im.wechat，@im.bot 是机器人。
        if (extId.endsWith("@im.bot")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    extId + " 是机器人自己的标识，不能加进白名单。"
                            + "你要填的是发消息那人的标识，形如 o9cq80xxxxxx@im.wechat。"
                            + "让对方先发一条消息，被拒时机器人会把他的标识回给他。");
        }
        // 绑定的系统账号：有了它，这个人跟机器人说话时才走自己的 AI 总管。
        // 允许为空 —— 先放进来、之后再决定绑谁，是很常见的操作顺序。
        Long bindUserId = toLong(req.get("userId"));
        var u = new com.aihub.channel.entity.ChannelUser();
        u.setChannelId(c.getId());
        u.setExternalUserId(extId);
        u.setDisplayName(str(req.get("displayName")));
        u.setUserId(bindUserId);
        u.setAllowed(1);
        u.setNote(str(req.get("note")));
        if (bindUserId != null) {
            // 一个系统账号只能绑一个微信（V19 有唯一索引）。先手工解掉旧的，
            // 换号时管理员就不用手动去清另一行，也不会撞唯一索引报 500。
            channelUserMapper.unbindUser(bindUserId);
        }
        channelUserMapper.insert(u);
        // 人已经放进来了，对应的被拒记录就该消掉 —— 留着会让管理员以为
        // 这个人还没处理，反复去点同一条。
        rejectRecorder.forget(c.getId(), extId);
        log.info("白名单新增：渠道={} 用户={} 绑定账号={}", c.getChannelKey(), extId, bindUserId);
        // 加白名单 = 授权某个人可以通过微信驱动 AI 干活，这是权限变更，必须留痕
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_CHANNEL, c.getChannelKey(),
                "微信白名单新增 " + extId + (bindUserId == null ? "" : "（绑定账号 " + bindUserId + "）"),
                "备注：" + str(req.get("note")));
        return R.ok(channelUserMapper.selectByChannel(c.getId()));
    }

    /**
     * 把白名单里的一条微信绑到某个系统账号上（传 null 解绑）。
     *
     * <p>这是"一人一个 AI 总管"的入口：绑定之后，这条微信发来的消息会走
     * 那个账号自己的身份（职责/性格/规则都是他自己的），而不再用兜底的小明。
     * 解绑后立刻退回兜底身份 —— 不需要重启，因为消息处理时是按库里实时查的。
     */
    @PostMapping("/users/{id}/bind")
    public R<Object> bindUser(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        var u = channelUserMapper.selectById(id);
        if (u == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "白名单记录不存在");
        }
        Long bindUserId = toLong(req.get("userId"));
        if (bindUserId != null) {
            // 账号必须真实存在。放着不查的后果实测过：拿 userId=2 去绑，
            // 而实际用户只有 1 和 5 —— 接口返回成功，白名单挂了个不存在的账号 id，
            // 这条微信发消息进来会去查一个查不到的账号，然后静默退回兜底身份，
            // 表现是"绑了但没生效"，两边都看不出错在哪。
            if (userMapper.selectById(bindUserId) == null) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "账号 " + bindUserId + " 不存在");
            }
            var occupied = channelUserMapper.selectByUserId(bindUserId);
            if (occupied != null && !occupied.getId().equals(id)) {
                // 说清冲突对象，否则管理员只知道"绑不上"，不知道是跟谁撞了
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "账号 " + bindUserId + " 已经绑定了微信 " + occupied.getExternalUserId()
                                + "，请先解绑那一条");
            }
        }
        channelUserMapper.bindUser(id, bindUserId);
        log.warn("微信白名单 {} 的绑定账号改为 {}", u.getExternalUserId(), bindUserId);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_CHANNEL, String.valueOf(u.getChannelId()),
                (bindUserId == null ? "解绑" : "绑定账号 " + bindUserId + "：") + u.getExternalUserId());
        return R.ok(channelUserMapper.selectByChannel(u.getChannelId()));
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

    /**
     * 宽松地把 JSON 里的数字转成 Long。
     *
     * <p>前端有时传数字、有时传字符串（下拉框取的值天生是字符串），
     * 用 {@code (Long) o} 强转会 ClassCastException，而且报错信息完全看不出
     * 是哪个字段的问题。
     */
    private static Long toLong(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "不是合法的数字：" + s);
        }
    }
}
