package com.aihub.channel.service;

import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 出站消息发送：把小明的回复推回微信。
 *
 * <p>走 WeClaw 的本地 HTTP API（默认 {@code 127.0.0.1:18011}）：
 * <pre>
 * POST /api/send
 * {"to": "user_id@im.wechat", "text": "...", "media": "<url 或本地绝对路径>"}
 * </pre>
 * 核实自 WeClaw README 的 "Local HTTP API" 一节。
 *
 * <p><b>为什么要把 WeClaw 的返回码当回事</b>：它的 README 明确写了三种结果：
 * <ul>
 *   <li>成功 → 200</li>
 *   <li>微信暂不允许推送（24 小时窗口过期）或网络不通 → <b>503</b>，
 *       体是 {@code {"status":"queued"|"failed","reason":"window"|"network"}}</li>
 * </ul>
 * 这两种都不是"失败"，而是"进了待发箱，会在用户下次发消息时补发"。
 * 如果按普通 HTTP 错误处理，用户会看到"发送失败"但实际上消息会到 ——
 * 这种误报会让人反复重试，反而触发风控。所以 503 要单独识别成 QUEUED。
 */
@Service
public class ChannelSendService {

    private static final Logger log = LoggerFactory.getLogger(ChannelSendService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 发消息不该拖太久：WeClaw 是本地服务，正常几十毫秒。 */
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final HubMessageMapper messageMapper;

    public ChannelSendService(HubMessageMapper messageMapper) {
        this.messageMapper = messageMapper;
    }

    /** 一次发送的结果。queued=true 表示进了 WeClaw 的待发箱，不是失败。 */
    public record SendResult(boolean ok, boolean queued, String reason, String rawResponse) {
    }

    /**
     * 发送文本消息。
     *
     * @param to WeClaw 的用户标识，形如 {@code xxx@im.wechat}
     */
    public SendResult sendText(HubChannel channel, String to, String text) {
        if (channel == null) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY, "没有可用的通信渠道");
        }
        String base = channel.getGatewayUrl();
        if (base == null || base.isBlank()) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                    "渠道 " + channel.getChannelKey() + " 没有配置网关地址，无法发送消息");
        }
        if (to == null || to.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "缺少接收者标识（to）");
        }
        if (text == null || text.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "消息内容不能为空");
        }

        String url = trimTrailingSlash(base) + "/api/send";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("to", to);
        body.put("text", text);

        try {
            String json = MAPPER.writeValueAsString(body);
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));

            // 网关令牌：WeClaw 本地 API 默认不校验，但允许加头；
            // 配了环境变量就带上，没配就不带（不要发空 Authorization）
            String token = resolveToken(channel);
            if (token != null && !token.isBlank()) {
                rb.header("Authorization", "Bearer " + token);
            }

            HttpResponse<String> resp = httpClient().send(rb.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            String raw = resp.body();

            if (code == 200) {
                return new SendResult(true, false, null, raw);
            }
            if (code == 503) {
                // 待发箱，不是失败。解析 reason 以便如实告诉用户为什么还没到。
                String reason = "unknown";
                String status = "queued";
                try {
                    JsonNode n = MAPPER.readTree(raw);
                    reason = n.path("reason").asText("unknown");
                    status = n.path("status").asText("queued");
                } catch (RuntimeException ignored) {
                    // 体不是 JSON 时按 queued 处理：503 本身就是"暂不可发"的语义
                }
                boolean queued = "queued".equals(status);
                String human = switch (reason) {
                    case "window" -> "微信 24 小时推送窗口已过期，消息已进待发箱，你下次发消息时会自动补发";
                    case "network" -> "网络不通，消息已进待发箱，恢复后会自动补发";
                    default -> "消息已进待发箱，稍后自动补发";
                };
                log.warn("WeClaw 返回 503（{}），{}", reason, human);
                return new SendResult(queued, queued, human, raw);
            }
            log.warn("发送到微信失败：HTTP {} {}", code, abbreviate(raw));
            return new SendResult(false, false, "网关返回 HTTP " + code + "：" + abbreviate(raw), raw);
        } catch (java.io.IOException e) {
            // 网关没起来是最常见的：说人话，否则用户只看到 Connection refused。
            // 注意 getMessage() 对 ConnectException 常常返回 null，
            // 直接拼进提示会变成"连不上：null"，比不说还糟 —— 所以要用类型名兜底。
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("连接 WeClaw 失败：{}", why);
            return new SendResult(false, false,
                    "连不上微信网关（" + url + "）：" + why
                            + "。请确认 WeClaw 已启动（weclaw start）", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SendResult(false, false, "发送被中断", null);
        }
    }

    /**
     * 把一条出站消息落库，并记录发送结果。
     *
     * <p>先落库再发还是先发再落库？这里选择**先落库**：
     * 如果先发后落库，进程在两者之间崩掉就会丢记录，用户看到微信收到过、
     * 但系统里查不到 —— 这种"数据不一致"比"发了没发成"难排查得多。
     */
    /** 出站消息的公共部分：方向、类型、超长截断。截断规则必须两处一致。 */
    private HubMessage buildOutbound(Long sessionId, String text) {
        HubMessage m = new HubMessage();
        m.setSessionId(sessionId);
        m.setDirection(HubMessage.DIR_OUT);
        m.setContentType(HubMessage.TYPE_TEXT);
        boolean truncated = text != null && text.length() > HubMessage.MAX_CONTENT;
        m.setContent(truncated ? text.substring(0, HubMessage.MAX_CONTENT) : text);
        m.setTruncated(truncated ? 1 : 0);
        return m;
    }

    /**
     * 记一条"按设计没有主动推送"的出站消息。
     *
     * <p>和 {@link #recordOutbound} 的区别是状态：那个方法的 result==null
     * 会写成 FAILED + "未尝试发送"，而这里写 SKIPPED。
     *
     * <p>为什么非要分开：WeClaw 的 HTTP 模式不携带发送者标识，这种会话
     * 我们本来就发不出去（回复随 HTTP 响应返回给网关），但它被记成
     * "失败"之后，页面上和真正的发送失败一模一样地标红。用户看到一屏
     * 红色会去查通道，而通道是好的 —— "查不出问题"比"有问题"更耗人。
     */
    public HubMessage recordSkipped(Long sessionId, String text, String reason) {
        HubMessage m = buildOutbound(sessionId, text);
        m.setSendStatus(HubMessage.SEND_SKIPPED);
        m.setSendError(reason);
        messageMapper.insert(m);
        return m;
    }

    public HubMessage recordOutbound(Long sessionId, String text, SendResult result) {
        HubMessage m = buildOutbound(sessionId, text);
        if (result == null) {
            m.setSendStatus(HubMessage.SEND_FAILED);
            m.setSendError("未尝试发送");
        } else if (result.ok()) {
            m.setSendStatus(result.queued() ? HubMessage.SEND_QUEUED : HubMessage.SEND_SENT);
            m.setSendError(result.queued() ? result.reason() : null);
        } else {
            m.setSendStatus(HubMessage.SEND_FAILED);
            m.setSendError(abbreviate(result.reason()));
        }
        messageMapper.insert(m);
        return m;
    }

    /**
     * 连通性检查：打网关的根路径。
     *
     * <p>为什么不打 /api/send 探活：那会真的发一条消息出去。
     * 探活必须是只读的。
     */
    public record HealthResult(boolean reachable, String detail) {
    }

    public HealthResult checkGateway(HubChannel channel) {
        if (channel == null || channel.getGatewayUrl() == null || channel.getGatewayUrl().isBlank()) {
            return new HealthResult(false, "未配置网关地址");
        }
        String base = trimTrailingSlash(channel.getGatewayUrl());
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/"))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient().send(req, HttpResponse.BodyHandlers.ofString());
            // 任何 HTTP 响应都说明网关活着（哪怕 404 —— 说明端口有人监听且是 HTTP 服务）
            return new HealthResult(true, "网关可达，HTTP " + resp.statusCode());
        } catch (java.io.IOException e) {
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new HealthResult(false, "连不上 " + base + "：" + why
                    + "（WeClaw 未启动或地址不对）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new HealthResult(false, "探活被中断");
        }
    }

    private String resolveToken(HubChannel channel) {
        String envName = channel.getTokenEnv();
        if (envName == null || envName.isBlank()) {
            return null;
        }
        return System.getenv(envName);
    }

    private HttpClient httpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                // 本地网关，不需要代理；固定 HTTP/1.1 避免 h2c 协商问题
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static String trimTrailingSlash(String s) {
        String t = s.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 400 ? t : t.substring(0, 400) + "…";
    }
}
