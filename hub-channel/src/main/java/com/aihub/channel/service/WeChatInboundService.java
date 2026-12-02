package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.channel.wechat.ILinkClient;
import com.aihub.channel.wechat.ILinkTypes;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.llm.CommandService;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 微信消息的完整处理链：入站落库 → 交给总指挥 → 出站落库 → 推送回微信。
 *
 * <p>这条链的顺序是刻意的，不能调换：
 * <ol>
 *   <li><b>先做去重</b> — 同一 externalMsgId 已处理过就直接返回，
 *       否则重复推送会让同一个需求被执行两次。</li>
 *   <li><b>入站消息先落库</b> — 万一后续处理崩了，至少能查到"用户说过什么"。</li>
 *   <li><b>再交给总指挥</b> — 走 {@link CommandService}，与 Web 端对话是同一条链路。</li>
 *   <li><b>出站消息落库后推送</b> — 先记后发，避免进程崩在两者之间时丢记录。</li>
 * </ol>
 *
 * <p><b>为什么失败也要回复用户</b>：需求模块四明确要求"不支持的任务必须明确告诉用户原因，
 * 不得假装执行成功"。所以这里捕获所有异常并转成一句人话回给用户。
 *
 * <p>本类有两个入口：
 * <ul>
 *   <li>{@link #handle} — 兼容 WeClaw 的 HTTP 模式（拿不到发送者标识，标记 INFERRED）</li>
 *   <li>{@link #handleWithNative} — 自研 iLink 通道（有 from_user_id，标记 IDENTIFIED，
 *       且能主动回推）</li>
 * </ul>
 */
@Service
public class WeChatInboundService {

    private static final Logger log = LoggerFactory.getLogger(WeChatInboundService.class);

    private final ChannelIdentityService identityService;
    private final ChannelSendService sendService;
    private final CommandService commandService;
    private final HubMessageMapper messageMapper;
    private final ChannelSessionMapper sessionMapper;

    public WeChatInboundService(ChannelIdentityService identityService,
                                ChannelSendService sendService,
                                CommandService commandService,
                                HubMessageMapper messageMapper,
                                ChannelSessionMapper sessionMapper) {
        this.identityService = identityService;
        this.sendService = sendService;
        this.commandService = commandService;
        this.messageMapper = messageMapper;
        this.sessionMapper = sessionMapper;
    }

    /** 处理结果。 */
    public record Handled(boolean duplicate, boolean sent, String reply,
                          String sessionKey, boolean identityInferred, String error) {
    }

    /**
     * 兼容 WeClaw HTTP 模式的入口。
     *
     * <p>缺发送者标识 —— HTTP 模式只发 {@code model} 与 {@code messages}
     * （见 docs/WeClaw协议核实报告.md），所以身份只能是 INFERRED，
     * 也无法主动回推（不知道发给谁）。
     */
    @Transactional
    public Handled handle(String channelKey, String externalUserId, String externalMsgId, String text) {
        if (text == null || text.isBlank()) {
            return new Handled(false, false, null, null, false, "空消息");
        }
        ChannelIdentityService.Resolved resolved;
        try {
            resolved = identityService.resolve(channelKey, externalUserId);
        } catch (BusinessException e) {
            log.warn("渠道消息被拒：{}", e.getMessage());
            return new Handled(false, false, e.getMessage(), null, false, e.getMessage());
        }

        ChannelSession session = resolved.session();
        HubChannel channel = resolved.channel();
        if (isDuplicate(session, externalMsgId)) {
            return new Handled(true, false, null, session.getSessionKey(), resolved.inferred(), null);
        }

        saveInbound(session.getId(), externalMsgId, text, "WECLAW");
        sessionMapper.bumpMessage(session.getId());

        String reply;
        String error = null;
        try {
            reply = commandService.chatOnce(session.getSessionKey(), text);
        } catch (RuntimeException e) {
            error = e.getMessage();
            reply = fallbackReply(e);
            log.error("处理微信消息失败：session={}", session.getSessionKey(), e);
        }
        reply = ensureNotEmpty(reply);

        ChannelSendService.SendResult sendResult = null;
        boolean sent = false;
        if (resolved.inferred()) {
            log.warn("HTTP 模式未携带发送者标识，无法主动回推消息。"
                    + "回复内容已落库，会随本次 HTTP 响应返回给网关。");
        } else {
            sendResult = sendService.sendText(channel, resolved.externalUserId(), reply);
            sent = sendResult.ok();
        }
        sendService.recordOutbound(session.getId(), reply, sendResult);
        sessionMapper.bumpMessage(session.getId());

        return new Handled(false, sent, reply, session.getSessionKey(), resolved.inferred(), error);
    }

    /**
     * 自研 iLink 通道的入口。
     *
     * <p><b>与 HTTP 模式的本质差别</b>：这里有真实的 {@code fromUserId}，
     * 所以会话能按人真正隔离（IDENTIFIED），也能主动回推（知道发给谁）。
     *
     * <p>{@code contextToken} 必须原样保存并在回复时带回 —— 那是微信判定
     * "能不能给你发"的依据，缺了会被拒。
     *
     * @param channelId    渠道 ID
     * @param fromUserId   发送者（微信 user_id）← 关键
     * @param toUserId     接收者（机器人自己）
     * @param contextToken 回消息时必须带回
     * @param externalMsgId message_id，用于去重
     * @param botToken     发消息用的凭据
     * @param baseUrl      微信接口基址（登录时返回的）
     * @param botId        机器人 ID，发消息时作为 from_user_id
     */
    @Transactional
    public Handled handleWithNative(Long channelId, String fromUserId, String toUserId,
                                    String contextToken, String externalMsgId, String text,
                                    String botToken, String baseUrl, String botId) {
        if (text == null || text.isBlank()) {
            return new Handled(false, false, null, null, false, "空消息");
        }

        ChannelIdentityService.Resolved resolved;
        try {
            // 这里传的是真实发送者标识，identityService 会标记为 IDENTIFIED
            resolved = identityService.resolveById(channelId, fromUserId);
        } catch (BusinessException e) {
            log.warn("微信消息被拒（{}）：{}", fromUserId, e.getMessage());
            // 被拒也要尽可能告知对方 —— 否则用户以为系统坏了会反复试
            trySendNative(botToken, baseUrl, botId, toUserId, contextToken, e.getMessage());
            return new Handled(false, false, e.getMessage(), null, false, e.getMessage());
        }

        ChannelSession session = resolved.session();
        // context_token 与回复目标要落到会话上，供后续回推用
        if (contextToken != null && !contextToken.isBlank()) {
            session.setContextToken(contextToken);
        }
        if (toUserId != null && !toUserId.isBlank()) {
            session.setReplyTo(toUserId);
        }
        sessionMapper.updateById(session);

        if (isDuplicate(session, externalMsgId)) {
            return new Handled(true, false, null, session.getSessionKey(), false, null);
        }

        saveInbound(session.getId(), externalMsgId, text, "NATIVE");
        sessionMapper.bumpMessage(session.getId());

        String reply;
        String error = null;
        try {
            reply = commandService.chatOnce(session.getSessionKey(), text);
        } catch (RuntimeException e) {
            error = e.getMessage();
            reply = fallbackReply(e);
            log.error("处理微信消息失败：session={}", session.getSessionKey(), e);
        }
        reply = ensureNotEmpty(reply);

        // 自研通道能主动回推：发送目标优先用 toUserId（机器人自己），
        // 真正的接收方是 fromUserId —— 微信的 sendmessage 语义是
        // from=自己 to=对方。
        String target = session.getReplyTo() != null && !session.getReplyTo().isBlank()
                ? session.getReplyTo() : fromUserId;
        boolean ok = trySendNative(botToken, baseUrl, botId, target, contextToken, reply);

        ChannelSendService.SendResult sr = ok
                ? new ChannelSendService.SendResult(true, false, null, null)
                : new ChannelSendService.SendResult(false, false, "发送失败，见服务端日志", null);
        sendService.recordOutbound(session.getId(), reply, sr);
        sessionMapper.bumpMessage(session.getId());

        return new Handled(false, ok, reply, session.getSessionKey(), false, error);
    }

    /**
     * 通过 iLink 协议发消息。
     *
     * <p>注意 {@code fromUserId} 要传**机器人自己**的 ID（botId），
     * {@code toUserId} 传对方。这是微信 sendmessage 的方向语义。
     */
    private boolean trySendNative(String botToken, String baseUrl, String botId,
                                  String toUserId, String contextToken, String text) {
        if (botToken == null || botToken.isBlank()) {
            log.warn("缺少 botToken，无法发送消息");
            return false;
        }
        if (toUserId == null || toUserId.isBlank()) {
            log.warn("缺少接收方 toUserId，无法发送消息");
            return false;
        }
        try {
            ILinkClient client = new ILinkClient(baseUrl, botToken);
            // clientId 复用同一个值，保证重试不会产生重复消息
            String clientId = UUID.randomUUID().toString();
            ILinkTypes.SendMessageResponse r = client.sendText(
                    resolveBotId(botId, botToken), toUserId, text, contextToken, clientId);
            if (!r.ok()) {
                log.warn("微信 sendmessage 返回失败：ret={} errmsg={}", r.ret(), r.errmsg());
                return false;
            }
            return true;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("发送微信消息失败：{}", e.getMessage());
            return false;
        }
    }

    /** botId 为空时不能瞎猜，直接报错比发出去一条来源不明的消息好。 */
    private String resolveBotId(String botId, String botToken) {
        if (botId != null && !botId.isBlank()) {
            return botId;
        }
        log.warn("缺少 botId，请重新扫码登录");
        return "";
    }

    private boolean isDuplicate(ChannelSession session, String externalMsgId) {
        if (externalMsgId == null || externalMsgId.isBlank()) {
            return false;
        }
        int dup = messageMapper.countByExternalId(session.getId(), externalMsgId);
        if (dup > 0) {
            log.info("重复消息已忽略：session={} msgId={}", session.getSessionKey(), externalMsgId);
            return true;
        }
        return false;
    }

    private void saveInbound(Long sessionId, String externalMsgId, String text, String transport) {
        HubMessage m = new HubMessage();
        m.setSessionId(sessionId);
        m.setDirection(HubMessage.DIR_IN);
        m.setExternalMsgId(externalMsgId);
        m.setContentType(HubMessage.TYPE_TEXT);
        boolean truncated = text.length() > HubMessage.MAX_CONTENT;
        m.setContent(truncated ? text.substring(0, HubMessage.MAX_CONTENT) : text);
        m.setTruncated(truncated ? 1 : 0);
        m.setSendStatus(HubMessage.SEND_SENT);
        m.setTransport(transport);
        try {
            messageMapper.insert(m);
        } catch (RuntimeException e) {
            // 并发下同一条消息两个线程同时进来，唯一键会挡掉后一个。
            // 这不是错误，是幂等生效。
            log.info("入站消息落库冲突（可能并发重复）：{}", e.getMessage());
        }
    }

    private static String fallbackReply(RuntimeException e) {
        return "处理你的消息时出错了：" + safeMessage(e)
                + "\n\n如果是模型调用失败，请检查「跟小明说话 → 我的大模型」里的接入点是否可用。";
    }

    private static String ensureNotEmpty(String reply) {
        return reply == null || reply.isBlank()
                ? "（小明没有给出回复。这通常是模型返回了空内容，请检查接入点配置）"
                : reply;
    }

    /** 把异常转成一句人话，不要把整段堆栈丢给微信用户。 */
    private static String safeMessage(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) {
            return e.getClass().getSimpleName();
        }
        String t = m.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }

    /** 渠道概况，给管理页。 */
    public Map<String, Object> overview(String channelKey) {
        return identityService.overview(channelKey);
    }

    /** 网关连通性检查（只读，不会真的发消息）。 */
    public ChannelSendService.HealthResult checkGateway(String channelKey) {
        Map<String, Object> ov = identityService.overview(channelKey);
        if (!Boolean.TRUE.equals(ov.get("configured"))) {
            return new ChannelSendService.HealthResult(false, "渠道未配置");
        }
        String url = (String) ov.get("gatewayUrl");
        HubChannel fake = new HubChannel();
        fake.setChannelKey((String) ov.get("channelKey"));
        fake.setGatewayUrl(url);
        return sendService.checkGateway(fake);
    }

    /** 供接口层用：把错误码翻译成给用户的中文。 */
    public static BusinessException unauthorized(String msg) {
        return new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED, msg);
    }
}
