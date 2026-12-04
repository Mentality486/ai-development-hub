package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.AuditSink;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 微信扫码登录。
 *
 * <p>协议（核实自 WeClaw 的 {@code ilink/auth.go}）：
 * <pre>
 * GET /ilink/bot/get_bot_qrcode?bot_type=3
 *   → { "qrcode": "&lt;code&gt;", "qrcode_img_content": "&lt;图片内容&gt;" }
 *
 * 轮询 GET /ilink/bot/get_qrcode_status?qrcode=&lt;code&gt;
 *   → status: wait / scaned / confirmed / expired
 *   confirmed 时带 bot_token / ilink_bot_id / baseurl / ilink_user_id
 * </pre>
 *
 * <p><b>为什么把轮询状态放内存而不是数据库</b>：登录是一个几十秒的短过程，
 * 状态只对当前这次登录有意义。落库反而要清理过期记录。
 * 进程重启时正在进行的登录本来就该重来。
 *
 * <p>用 {@link ConcurrentHashMap} 存是因为：发起登录的是一次 HTTP 请求，
 * 查询状态的可能是另一次（前端在轮询），两者可能并发。
 */
@Service
public class WeChatLoginService {

    private static final Logger log = LoggerFactory.getLogger(WeChatLoginService.class);

    /** 登录会话在内存里保留 10 分钟。二维码本身约 2-3 分钟过期。 */
    private static final long SESSION_TTL_MS = 10 * 60 * 1000L;

    private final HubChannelMapper channelMapper;
    private final ChannelCredentialMapper credentialMapper;

    /**
     * 审计埋点。可选依赖 —— 单测里没有这个 bean。
     *
     * <p><b>为什么扫码登录一定要留痕</b>：这一次点击把某个真实微信号和整个中枢
     * 绑在了一起，之后它收到的每条消息都会进系统、都能触发 Agent 执行。
     * 事后如果有人问"这条消息是谁授权进来的"，库里的凭据只记录"哪个 bot"，
     * 不记录"谁点的扫码"。这里补上后者。
     */
    private final ObjectProvider<AuditSink> auditProvider;

    /** loginId -> 登录状态。 */
    private final Map<String, LoginSession> sessions = new ConcurrentHashMap<>();

    /** 单测用的两参构造器。 */
    public WeChatLoginService(HubChannelMapper channelMapper,
                              ChannelCredentialMapper credentialMapper) {
        this(channelMapper, credentialMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WeChatLoginService(HubChannelMapper channelMapper,
                              ChannelCredentialMapper credentialMapper,
                              ObjectProvider<AuditSink> auditProvider) {
        this.channelMapper = channelMapper;
        this.credentialMapper = credentialMapper;
        this.auditProvider = auditProvider;
    }

    private AuditSink audit() {
        AuditSink sink = auditProvider == null ? null : auditProvider.getIfAvailable();
        return sink == null ? AuditSink.NONE : sink;
    }

    /** 一次登录的状态。 */
    public static final class LoginSession {
        final String loginId;
        final String qrcode;
        final String qrImage;
        /** 这次登录要落到哪条渠道。发起时就定下来，轮询确认时不再重查。 */
        final Long channelId;
        final long createdAt = System.currentTimeMillis();
        /** wait / scaned / confirmed / expired / error */
        volatile String status = ILinkTypes.QRStatusResponse.STATUS_WAIT;
        volatile String error;
        volatile String botId;
        volatile String baseUrl;
        /**
         * 凭据是否已经落过库。
         *
         * <p><b>为什么需要它</b>：{@code get_qrcode_status} 是长轮询，服务端会把请求
         * 挂住几十秒才返回。前端每 2 秒发一次、每次几十秒才回，用户扫码确认的那一刻
         * 会有一批请求几乎同时带着 {@code confirmed} 返回。它们都通过了上面那个
         * 「状态还不是 confirmed 就去问微信」的判断（判断那一刻确实都还不是），
         * 于是一个登录会走好几次 {@code persist}。
         *
         * <p>后果不只是弹几个提示：第一个请求 insert 了凭据、后面的 selectByBotId
         * 拿到同一个 bot 转去 update，日志里出现"登录成功"和"重新登录成功"交替刷屏，
         * 而且中间任何一次 {@code disableOthers} 都可能把刚建好的那条停用掉。
         *
         * <p>用 CAS 保证只有第一个进得去；落库失败要放回来，否则一次异常就把这次
         * 登录钉死成"永远不落库"。
         */
        final java.util.concurrent.atomic.AtomicBoolean persisted =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        LoginSession(String loginId, String qrcode, String qrImage, Long channelId) {
            this.loginId = loginId;
            this.qrcode = qrcode;
            this.qrImage = qrImage;
            this.channelId = channelId;
        }

        boolean expiredByTime() {
            return System.currentTimeMillis() - createdAt > SESSION_TTL_MS;
        }
    }

    /**
     * 发起一次登录：取二维码。
     *
     * @return 含 loginId 与二维码内容；前端拿 loginId 轮询状态
     */
    public Map<String, Object> startLogin() {
        return startLogin(null);
    }

    /**
     * 发起一次登录，并指定登录到哪条渠道。
     *
     * <p><b>为什么要这个参数</b>：以前这里只认 {@code selectDefault()}，
     * 于是第二个微信号扫码之后会被塞进同一条渠道，再把第一个号停用 ——
     * 用户看到的现象是"我明明又连了一个号，原来那个号反而掉线了"。
     * 一个微信号就该对应一条渠道，登录时必须说清是哪条。
     *
     * @param channelKey 渠道标识；null 表示默认渠道（保持旧行为）
     */
    public Map<String, Object> startLogin(String channelKey) {
        cleanupExpired();
        HubChannel channel = channelOf(channelKey);
        ILinkClient client = ILinkClient.unauthenticated();
        ILinkTypes.QRCodeResponse qr;
        try {
            qr = client.fetchQrCode();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 网络问题是最可能的：说清是"拿不到二维码"，不要让人以为扫码坏了
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                    "获取微信登录二维码失败：" + safe(e) + "。请检查这台机器能否访问 "
                            + ILinkTypes.DEFAULT_BASE_URL);
        }
        if (qr.qrcode() == null || qr.qrcode().isBlank()) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                    "微信返回的二维码为空，可能是接口变更。请检查协议实现是否仍匹配");
        }

        String loginId = java.util.UUID.randomUUID().toString().replace("-", "");
        var session = new LoginSession(loginId, qr.qrcode(), qr.qrcodeImgContent(), channel.getId());
        sessions.put(loginId, session);
        log.info("已发起微信登录，loginId={}，渠道={}（{}）",
                loginId, channel.getChannelKey(), channel.getId());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("loginId", loginId);
        m.put("qrcode", qr.qrcode());
        // 微信返回的 qrcode_img_content 是**要编码进二维码的内容**（一个 liteapp URL），
        // 不是图片。直接当 <img src> 会裂图 —— 实测该 URL 返回 Content-Type: text/html。
        // 所以这里在服务端画成 PNG 的 data URI 给前端直接用。
        m.put("qrcodeImage", QrCodeGenerator.toDataUri(qr.qrcodeImgContent()));
        // 原文也带着：万一画图失败（内容过长等），前端还能降级显示，不至于完全没法用
        m.put("qrcodeContent", qr.qrcodeImgContent());
        m.put("status", session.status);
        m.put("channelKey", channel.getChannelKey());
        m.put("channelId", channel.getId());
        return m;
    }

    /**
     * 查一次登录状态。前端每隔一两秒调一次。
     *
     * <p>只有状态真的是 confirmed 才落库保存凭据 —— 别的状态都没有 token 可存。
     *
     * <p><b>并发是常态，不是异常</b>：{@code get_qrcode_status} 是长轮询，单次挂住
     * 约 30 秒（实测 30.1s）。用户扫码确认的那一瞬间，先前积压的多个请求会一起
     * 带着 {@code confirmed} 返回。这里做两件事：①落库用 CAS 只让第一个进去；
     * ②一旦拿到终态就立刻写回 {@code s.status}，让后到的请求走"已有结论不再问微信"
     * 的短路，而不是继续调微信接口。
     */
    public Map<String, Object> pollLogin(String loginId) {
        LoginSession s = sessions.get(loginId);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "登录会话不存在或已过期（可能是后端重启了）。请重新发起登录");
        }
        if (s.expiredByTime()) {
            s.status = ILinkTypes.QRStatusResponse.STATUS_EXPIRED;
        }
        // 已经有结论的就不再请求微信，省一次网络往返
        if (!ILinkTypes.QRStatusResponse.STATUS_CONFIRMED.equals(s.status)
                && !ILinkTypes.QRStatusResponse.STATUS_EXPIRED.equals(s.status)) {
            try {
                ILinkClient client = ILinkClient.unauthenticated();
                ILinkTypes.QRStatusResponse r = client.pollQrStatus(s.qrcode);
                applyStatus(s, r);
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                // 单次查询失败不把整个登录判死 —— 轮询本身会遇到网络抖动，
                // 下一次查询可能就成功了。只记错误供前端展示。
                s.error = safe(e);
                log.debug("查询扫码状态失败（将重试）：{}", e.getMessage());
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("loginId", s.loginId);
        m.put("status", s.status);
        m.put("error", s.error);
        if (ILinkTypes.QRStatusResponse.STATUS_CONFIRMED.equals(s.status)) {
            m.put("botId", s.botId);
            m.put("baseUrl", s.baseUrl);
        }
        return m;
    }

    /**
     * 把微信返回的一次扫码状态落到登录会话上，并在确认时落库。
     *
     * <p>抽成独立方法是为了能被单测直接调用 —— {@link #pollLogin} 里要
     * {@code new} 客户端打网络，测不到它，而"并发确认时只落一次库"恰恰是
     * 最容易写错、后果最脏的一段。
     *
     * <p>并发要点：长轮询下会有多个请求同时带着 {@code confirmed} 返回，
     * 它们都能通过外层的「状态还不是终态」判断。用 {@code persisted} 的 CAS
     * 保证只有一个真正落库，其余静默跳过（对调用方来说它们该返回的状态是一样的）。
     *
     * <p>包内可见（非 private）就是为了测试 —— 与其为了可测性造一个
     * "if (isTest)" 分支，不如让它暴露在同包内。
     */
    void applyStatus(LoginSession s, ILinkTypes.QRStatusResponse r) {
        if (r.status() != null) {
            s.status = r.status();
        }
        if (r.confirmed()) {
            // CAS：并发的这批请求里只有第一个真正落库，其余到此为止
            if (s.persisted.compareAndSet(false, true)) {
                try {
                    persist(s, r);
                } catch (RuntimeException e) {
                    // 落库抛异常就把标志放回来，下一次轮询还能再试
                    s.persisted.set(false);
                    throw e;
                }
                if (!ILinkTypes.QRStatusResponse.STATUS_CONFIRMED.equals(s.status)) {
                    // persist 内部判失败（缺 token / 没渠道）时状态会改成 error，
                    // 那种情况也不该再被后续请求反复重试落库
                    s.persisted.set(false);
                }
            }
        }
        if (r.expired()) {
            s.status = ILinkTypes.QRStatusResponse.STATUS_EXPIRED;
        }
    }

    /** 登录成功后落库。 */
    private void persist(LoginSession s, ILinkTypes.QRStatusResponse r) {
        if (r.botToken() == null || r.botToken().isBlank()) {
            s.status = "error";
            s.error = "微信返回 confirmed 但没有 bot_token，协议可能变了";
            log.error("扫码已确认但缺少 bot_token，无法保存凭据");
            return;
        }
        HubChannel channel = s.channelId == null ? null : channelMapper.selectById(s.channelId);
        if (channel == null) {
            channel = channelMapper.selectDefault();
        }
        if (channel == null) {
            s.status = "error";
            s.error = "没有可用的渠道，请先在「微信连接」里检查渠道配置";
            return;
        }

        // 同一个 bot 重复登录时更新而不是新建：否则 unique(bot_id) 会撞
        ChannelCredential exist = credentialMapper.selectByBotId(r.ilinkBotId());
        Long keepId;
        if (exist == null) {
            ChannelCredential c = new ChannelCredential();
            c.setChannelId(channel.getId());
            c.setBotToken(r.botToken());
            c.setBotId(r.ilinkBotId());
            c.setBaseUrl(r.baseUrl());
            c.setIlinkUserId(r.ilinkUserId());
            c.setStatus(ChannelCredential.STATUS_ACTIVE);
            c.setEnabled(1);
            credentialMapper.insert(c);
            keepId = c.getId();
            log.info("微信登录成功，凭据已保存：{}", c.safeSummary());
            audit().ok(AuditSink.ACTION_LOGIN, AuditSink.TARGET_CHANNEL, channel.getChannelKey(),
                    "微信扫码登录成功：" + c.getBotId() + "（渠道 " + channel.getChannelKey() + "）",
                    "扫码确认后绑定了机器人 " + c.getBotId() + "，该号收到的消息会进入中枢并可能触发 Agent 执行");
        } else {
            // 重登要重置游标：换了 token 之后旧游标可能失效
            exist.setBotToken(r.botToken());
            exist.setBaseUrl(r.baseUrl());
            exist.setIlinkUserId(r.ilinkUserId());
            exist.setStatus(ChannelCredential.STATUS_ACTIVE);
            exist.setEnabled(1);
            exist.setUpdatesBuf(null);
            exist.setLastMsgId(null);
            credentialMapper.updateById(exist);
            // updateById 跳过 null，游标清空必须走显式 SQL
            credentialMapper.updatePollProgress(exist.getId(), null, null);
            keepId = exist.getId();
            log.info("微信重新登录成功，凭据已更新，游标已重置：{}", exist.safeSummary());
        }

        // 关键：同一渠道的旧凭据必须停用。换号重扫会新增一条 bot_id 不同的记录，
        // 如果不停用旧的，库里就有两条 enabled，轮询器只取一条，很容易一直在问旧机器人 ——
        // 用户发的消息进了新机器人，系统却毫无反应。
        int disabled = credentialMapper.disableOthers(channel.getId(), keepId);
        if (disabled > 0) {
            log.info("已停用 {} 条旧的微信凭据（同一渠道只保留最新一个机器人）", disabled);
        }

        channelMapper.updateStatus(channel.getId(), HubChannel.STATUS_CONNECTED, null);
        s.botId = r.ilinkBotId();
        s.baseUrl = r.baseUrl();
        s.status = ILinkTypes.QRStatusResponse.STATUS_CONFIRMED;
    }

    /** 当前登录状态（不调微信，只看库里有没有可用凭据）。 */
    public Map<String, Object> currentCredential() {
        return currentCredential(null);
    }

    /**
     * 某条渠道的登录状态。
     *
     * @param channelKey 渠道标识；null 表示默认渠道
     */
    public Map<String, Object> currentCredential(String channelKey) {
        HubChannel channel = !StringUtils.hasText(channelKey)
                ? channelMapper.selectDefault() : channelMapper.selectByKey(channelKey);
        Map<String, Object> m = new LinkedHashMap<>();
        if (channel == null) {
            m.put("loggedIn", false);
            return m;
        }
        m.put("channelKey", channel.getChannelKey());
        ChannelCredential c = credentialMapper.selectByChannel(channel.getId());
        if (c == null) {
            m.put("loggedIn", false);
            return m;
        }
        m.put("loggedIn", true);
        m.put("botId", c.getBotId());
        m.put("baseUrl", c.getBaseUrl());
        m.put("status", c.getStatus());
        m.put("lastPollAt", c.getLastPollAt());
        m.put("lastError", c.getLastError());
        // 刻意不返回 botToken
        return m;
    }

    /** 退出登录：停用凭据，轮询循环会跳过它。 */
    public void logout() {
        logout(null);
    }

    /**
     * 退出某条渠道的登录。
     *
     * <p>必须按渠道：多号之后"退出登录"如果还是只动默认渠道，
     * 用户在第二个号上点退出，掉线的却是第一个号。
     */
    public void logout(String channelKey) {
        HubChannel channel = !StringUtils.hasText(channelKey)
                ? channelMapper.selectDefault() : channelMapper.selectByKey(channelKey);
        if (channel == null) {
            return;
        }
        ChannelCredential c = credentialMapper.selectByChannel(channel.getId());
        if (c != null) {
            credentialMapper.markExpired(c.getId(), "用户主动退出登录");
            log.warn("已退出微信登录：渠道={} botId={}", channel.getChannelKey(), c.getBotId());
            // 退出登录同样要留痕：登出之后这个号就不再往中枢送消息了，
            // "某天起微信突然不回话了"的排查第一步就是看有没有人退过登录。
            audit().ok(AuditSink.ACTION_LOGOUT, AuditSink.TARGET_CHANNEL, channel.getChannelKey(),
                    "退出了微信登录：" + c.getBotId() + "（渠道 " + channel.getChannelKey() + "）",
                    "凭据已标记失效，该号不再轮询、不再接收消息");
        } else {
            // 没有凭据也记一笔：用户点了退出但本来就没登录，
            // 页面上没有任何变化，事后看日志能解释"我点了为什么没反应"。
            audit().ok(AuditSink.ACTION_LOGOUT, AuditSink.TARGET_CHANNEL, channel.getChannelKey(),
                    "退出了微信登录：渠道 " + channel.getChannelKey() + " 本来就没有凭据",
                    "无凭据可清理，仅更新渠道状态为已断开");
        }
        channelMapper.updateStatus(channel.getId(), HubChannel.STATUS_DISCONNECTED, "已退出登录");
    }

    /** 按标识取渠道；不存在时明确报错，不要悄悄退回默认渠道。 */
    private HubChannel channelOf(String channelKey) {
        if (!StringUtils.hasText(channelKey)) {
            HubChannel def = channelMapper.selectDefault();
            if (def == null) {
                throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                        "没有可用的默认渠道，请先在「微信连接」里检查渠道配置");
            }
            return def;
        }
        HubChannel c = channelMapper.selectByKey(channelKey);
        if (c == null) {
            // 静默退回默认渠道会让用户以为"扫了这个号"，其实扫到了另一个号上
            throw new BusinessException(ErrorCode.PARAM_INVALID, "渠道不存在：" + channelKey);
        }
        return c;
    }

    private void cleanupExpired() {
        sessions.entrySet().removeIf(e -> e.getValue().expiredByTime());
    }

    private static String safe(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }
}
