package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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

    /** loginId -> 登录状态。 */
    private final Map<String, LoginSession> sessions = new ConcurrentHashMap<>();

    public WeChatLoginService(HubChannelMapper channelMapper,
                              ChannelCredentialMapper credentialMapper) {
        this.channelMapper = channelMapper;
        this.credentialMapper = credentialMapper;
    }

    /** 一次登录的状态。 */
    public static final class LoginSession {
        final String loginId;
        final String qrcode;
        final String qrImage;
        final long createdAt = System.currentTimeMillis();
        /** wait / scaned / confirmed / expired / error */
        volatile String status = ILinkTypes.QRStatusResponse.STATUS_WAIT;
        volatile String error;
        volatile String botId;
        volatile String baseUrl;

        LoginSession(String loginId, String qrcode, String qrImage) {
            this.loginId = loginId;
            this.qrcode = qrcode;
            this.qrImage = qrImage;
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
        cleanupExpired();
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
        var session = new LoginSession(loginId, qr.qrcode(), qr.qrcodeImgContent());
        sessions.put(loginId, session);
        log.info("已发起微信登录，loginId={}", loginId);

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
        return m;
    }

    /**
     * 查一次登录状态。前端每隔一两秒调一次。
     *
     * <p>只有状态真的是 confirmed 才落库保存凭据 —— 别的状态都没有 token 可存。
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
                if (r.status() != null) {
                    s.status = r.status();
                }
                if (r.confirmed()) {
                    persist(s, r);
                }
                if (r.expired()) {
                    s.status = ILinkTypes.QRStatusResponse.STATUS_EXPIRED;
                }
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

    /** 登录成功后落库。 */
    private void persist(LoginSession s, ILinkTypes.QRStatusResponse r) {
        if (r.botToken() == null || r.botToken().isBlank()) {
            s.status = "error";
            s.error = "微信返回 confirmed 但没有 bot_token，协议可能变了";
            log.error("扫码已确认但缺少 bot_token，无法保存凭据");
            return;
        }
        HubChannel channel = channelMapper.selectDefault();
        if (channel == null) {
            s.status = "error";
            s.error = "没有可用的默认渠道，请先在「微信连接」里检查渠道配置";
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
        HubChannel channel = channelMapper.selectDefault();
        Map<String, Object> m = new LinkedHashMap<>();
        if (channel == null) {
            m.put("loggedIn", false);
            return m;
        }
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
        HubChannel channel = channelMapper.selectDefault();
        if (channel == null) {
            return;
        }
        ChannelCredential c = credentialMapper.selectByChannel(channel.getId());
        if (c != null) {
            credentialMapper.markExpired(c.getId(), "用户主动退出登录");
            log.warn("已退出微信登录：botId={}", c.getBotId());
        }
        channelMapper.updateStatus(channel.getId(), HubChannel.STATUS_DISCONNECTED, "已退出登录");
    }

    private void cleanupExpired() {
        sessions.entrySet().removeIf(e -> e.getValue().expiredByTime());
    }

    private static String safe(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }
}
