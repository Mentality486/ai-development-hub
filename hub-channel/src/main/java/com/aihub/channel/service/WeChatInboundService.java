package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.llm.CommandService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 微信消息的完整处理链：入站落库 → 交给总指挥 → 出站落库 → 推送回微信。
 *
 * <p>这条链的顺序是刻意的，不能调换：
 * <ol>
 *   <li><b>先做去重</b> —— 同一 externalMsgId 已处理过就直接返回，
 *       否则重复推送会让同一个需求被执行两次（WeClaw 的语音消息确实会重复推）。</li>
 *   <li><b>入站消息先落库</b> —— 万一后续处理崩了，至少能查到"用户说过什么"。</li>
 *   <li><b>再交给总指挥</b> —— 走 {@link CommandService}，与 Web 端对话是同一条链路，
 *       保证"微信里说的"和"后台里说的"行为一致。</li>
 *   <li><b>出站消息落库后推送</b> —— 先记后发，避免进程崩在两者之间时丢记录。</li>
 * </ol>
 *
 * <p><b>为什么失败也要回复用户</b>：需求模块四明确要求"不支持的任务必须明确告诉用户原因，
 * 不得假装执行成功"。所以这里捕获所有异常并转成一句人话回给用户，
 * 而不是让微信那边静默无响应 —— 用户会以为系统坏了反复重试。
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

    /** 处理结果，给接口层组装 OpenAI 兼容响应或日志用。 */
    public record Handled(boolean duplicate, boolean sent, String reply,
                          String sessionKey, boolean identityInferred, String error) {
    }

    /**
     * 处理一条进来的微信消息。
     *
     * @param channelKey     渠道，可空（用默认渠道）
     * @param externalUserId 发送者标识，可空（HTTP 模式常态，见 ChannelIdentityService）
     * @param externalMsgId  微信侧消息 ID，可空；非空时用于去重
     * @param text           消息正文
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
            // 白名单拒绝：直接如实告诉对方，不进入总指挥。这是安全边界，不能吞。
            log.warn("渠道消息被拒：{}", e.getMessage());
            return new Handled(false, false, e.getMessage(), null, false, e.getMessage());
        }

        ChannelSession session = resolved.session();
        HubChannel channel = resolved.channel();

        // 1) 去重
        if (externalMsgId != null && !externalMsgId.isBlank()) {
            int dup = messageMapper.countByExternalId(session.getId(), externalMsgId);
            if (dup > 0) {
                log.info("重复消息已忽略：session={} msgId={}", session.getSessionKey(), externalMsgId);
                return new Handled(true, false, null, session.getSessionKey(),
                        resolved.inferred(), null);
            }
        }

        // 2) 入站落库
        saveInbound(session.getId(), externalMsgId, text);
        // 入站也算一条消息
        sessionMapper.bumpMessage(session.getId());

        // 3) 交给总指挥
        String reply;
        String error = null;
        try {
            reply = commandService.chatOnce(session.getSessionKey(), text);
        } catch (RuntimeException e) {
            // 不假装成功：把原因说清楚，让用户知道该修什么
            error = e.getMessage();
            reply = "处理你的消息时出错了：" + safeMessage(e)
                    + "\n\n如果是模型调用失败，请检查「跟小明说话 → 我的大模型」里的接入点是否可用。";
            log.error("处理微信消息失败：session={}", session.getSessionKey(), e);
        }

        if (reply == null || reply.isBlank()) {
            reply = "（小明没有给出回复。这通常是模型返回了空内容，请检查接入点配置）";
        }

        // 4) 出站落库 + 推送
        ChannelSendService.SendResult sendResult = null;
        boolean sent = false;
        if (resolved.inferred()) {
            // 拿不到发送者标识时无法回推 —— WeClaw 的 /api/send 必须指定 to。
            // 这种情况如实记录，不假装发了。
            log.warn("HTTP 模式未携带发送者标识，无法主动回推消息。"
                    + "回复内容已落库，会随本次 HTTP 响应返回给网关。");
        } else {
            sendResult = sendService.sendText(channel, resolved.externalUserId(), reply);
            sent = sendResult.ok();
        }
        sendService.recordOutbound(session.getId(), reply, sendResult);

        // 消息计数：入站一次、出站一次。
        //
        // 早期只调一次（把"一问一答"算成 1），但页面上标的是「消息数」，
        // 用户看到 2 条消息却显示 1 —— 数字对不上就会怀疑数据丢了。
        // 计数的意义是"这个会话有多少条记录"，那就该如实按条数算。
        sessionMapper.bumpMessage(session.getId());

        return new Handled(false, sent, reply, session.getSessionKey(), resolved.inferred(), error);
    }

    private void saveInbound(Long sessionId, String externalMsgId, String text) {
        HubMessage m = new HubMessage();
        m.setSessionId(sessionId);
        m.setDirection(HubMessage.DIR_IN);
        m.setExternalMsgId(externalMsgId);
        m.setContentType(HubMessage.TYPE_TEXT);
        boolean truncated = text.length() > HubMessage.MAX_CONTENT;
        m.setContent(truncated ? text.substring(0, HubMessage.MAX_CONTENT) : text);
        m.setTruncated(truncated ? 1 : 0);
        m.setSendStatus(HubMessage.SEND_SENT);
        try {
            messageMapper.insert(m);
        } catch (RuntimeException e) {
            // 并发下同一条消息两个线程同时进来，唯一键会挡掉后一个。
            // 这不是错误，是幂等生效。
            log.info("入站消息落库冲突（可能并发重复）：{}", e.getMessage());
        }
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
