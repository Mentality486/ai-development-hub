package com.aihub.channel.wechat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信 iLink（ClawBot）协议客户端。
 *
 * <p><b>这不是逆向的二进制协议，是标准 HTTP/JSON。</b> 核实自 WeClaw 的
 * {@code ilink/client.go}（MIT）：所有调用都是 {@code http.NewRequest} + {@code json.Marshal}，
 * 没有私有序列化、没有二进制帧、没有加密握手。所以完全可以用 Java 重写。
 *
 * <p>端点清单（基址默认 {@code https://ilinkai.weixin.qq.com}）：
 * <ul>
 *   <li>GET  {@code /ilink/bot/get_bot_qrcode?bot_type=3} 取二维码</li>
 *   <li>GET  {@code /ilink/bot/get_qrcode_status?qrcode=} 轮询扫码状态</li>
 *   <li>POST {@code /ilink/bot/getupdates} 拉消息（长轮询）</li>
 *   <li>POST {@code /ilink/bot/sendmessage} 发消息</li>
 *   <li>POST {@code /ilink/bot/getconfig} / {@code sendtyping} 正在输入</li>
 * </ul>
 *
 * <p><b>认证头</b>（三项缺一不可）：
 * <pre>
 * AuthorizationType: ilink_bot_token
 * Authorization: Bearer &lt;bot_token&gt;
 * X-WECHAT-UIN: base64(十进制随机 uint32)
 * </pre>
 *
 * <p><b>为什么 HTTP/1.1</b>：与项目里其他外部调用一致 —— 部分网关对 h2c 升级支持不完整，
 * 协商失败时表现为"连接超时"，很难排查。
 */
public class ILinkClient {

    private static final Logger log = LoggerFactory.getLogger(ILinkClient.class);
    /**
     * 序列化必须用 snake_case。
     *
     * <p><b>这一行是事故根因</b>：读取响应时我们手工用
     * {@code node.path("from_user_id")} 按蛇形取值，所以解析一直正常；
     * 但请求体走 {@code writeValueAsString} 序列化 record，默认是
     * camelCase，发出去变成 {@code {"fromUserId":...}}。微信那边认不出
     * 这两个字段，直接回 {@code {"ret":-2,"errmsg":"invalid arguments"}}。
     * 表现就是"消息收到了、回复也生成了，但用户永远收不到"。
     *
     * <p>实测对比：同样的 token 下 snake_case 返回
     * {@code {"message_id":7533789490619251336}}，camelCase 返回
     * {@code {"ret":-2,"errmsg":"invalid arguments"}}。
     */
    static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private final String baseUrl;
    private final String botToken;
    private final HttpClient http;
    /** 每次进程启动生成一次。协议要求它是 base64 编码的十进制随机数。 */
    private final String wechatUin;

    public ILinkClient(String baseUrl, String botToken) {
        this.baseUrl = trimSlash(baseUrl == null || baseUrl.isBlank()
                ? ILinkTypes.DEFAULT_BASE_URL : baseUrl);
        this.botToken = botToken == null ? "" : botToken;
        this.wechatUin = generateWechatUin();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** 未登录客户端，只用于登录流程（不需要 token）。 */
    public static ILinkClient unauthenticated() {
        return new ILinkClient(ILinkTypes.DEFAULT_BASE_URL, null);
    }

    // ------------------------------------------------------------ 登录

    /** 取登录二维码。 */
    public ILinkTypes.QRCodeResponse fetchQrCode() throws IOException, InterruptedException {
        String url = ILinkTypes.DEFAULT_BASE_URL + "/ilink/bot/get_bot_qrcode?bot_type=3";
        JsonNode n = doGet(url, Duration.ofSeconds(40));
        return new ILinkTypes.QRCodeResponse(
                text(n, "qrcode"), text(n, "qrcode_img_content"));
    }

    /**
     * 查一次扫码状态。
     *
     * <p>不在这里做轮询循环 —— 调用方（登录服务）需要能中断、能展示中间状态，
     * 循环写死在客户端里就没法给前端反馈"已扫码，请在手机上确认"。
     */
    public ILinkTypes.QRStatusResponse pollQrStatus(String qrcode) throws IOException, InterruptedException {
        String url = ILinkTypes.DEFAULT_BASE_URL + "/ilink/bot/get_qrcode_status?qrcode="
                + java.net.URLEncoder.encode(qrcode, StandardCharsets.UTF_8);
        JsonNode n = doGet(url, Duration.ofSeconds(40));
        return new ILinkTypes.QRStatusResponse(
                text(n, "status"), text(n, "bot_token"), text(n, "ilink_bot_id"),
                text(n, "baseurl"), text(n, "ilink_user_id"));
    }

    // ------------------------------------------------------------ 拉消息

    /**
     * 长轮询拉消息。
     *
     * @param buf 上次返回的游标，首次传空串
     * @return 响应；{@code getUpdatesBuf} 必须存下来给下一次用
     */
    public ILinkTypes.GetUpdatesResponse getUpdates(String buf) throws IOException, InterruptedException {
        var body = new ILinkTypes.GetUpdatesRequest(
                buf == null ? "" : buf, ILinkTypes.BaseInfo.v1());
        // 服务端长轮询 35 秒，客户端超时要留余量，否则每次都在服务端返回前自己先断
        JsonNode n = doPost("/ilink/bot/getupdates", body,
                Duration.ofSeconds(ILinkTypes.LONG_POLL_SECONDS + 15));

        var msgs = new java.util.ArrayList<ILinkTypes.WeixinMessage>();
        JsonNode arr = n.path("msgs");
        if (arr.isArray()) {
            for (JsonNode m : arr) {
                msgs.add(parseMessage(m));
            }
        }
        return new ILinkTypes.GetUpdatesResponse(
                n.path("ret").asInt(0),
                n.has("errcode") ? n.path("errcode").asInt() : null,
                text(n, "errmsg"),
                msgs,
                text(n, "get_updates_buf"),
                n.has("longpolling_timeout_ms") ? n.path("longpolling_timeout_ms").asInt() : null);
    }

    private ILinkTypes.WeixinMessage parseMessage(JsonNode m) {
        var items = new java.util.ArrayList<ILinkTypes.MessageItem>();
        JsonNode arr = m.path("item_list");
        if (arr.isArray()) {
            for (JsonNode it : arr) {
                items.add(parseItem(it));
            }
        }
        return new ILinkTypes.WeixinMessage(
                m.path("seq").asInt(0),
                m.has("message_id") ? m.path("message_id").asLong() : null,
                text(m, "from_user_id"),
                text(m, "to_user_id"),
                m.path("message_type").asInt(0),
                m.path("message_state").asInt(0),
                items,
                text(m, "context_token"));
    }

    private ILinkTypes.MessageItem parseItem(JsonNode it) {
        int type = it.path("type").asInt(0);
        ILinkTypes.TextItem textItem = null;
        ILinkTypes.ImageItem imageItem = null;
        ILinkTypes.VoiceItem voiceItem = null;
        ILinkTypes.VideoItem videoItem = null;
        ILinkTypes.FileItem fileItem = null;

        JsonNode t = it.path("text_item");
        if (t.isObject()) {
            textItem = new ILinkTypes.TextItem(text(t, "text"));
        }
        JsonNode img = it.path("image_item");
        if (img.isObject()) {
            imageItem = new ILinkTypes.ImageItem(text(img, "url"), media(img.path("media")),
                    text(img, "aeskey"),
                    img.has("mid_size") ? img.path("mid_size").asInt() : null);
        }
        JsonNode v = it.path("voice_item");
        if (v.isObject()) {
            voiceItem = new ILinkTypes.VoiceItem(media(v.path("media")),
                    v.has("voice_size") ? v.path("voice_size").asInt() : null,
                    v.has("encode_type") ? v.path("encode_type").asInt() : null,
                    v.has("bits_per_sample") ? v.path("bits_per_sample").asInt() : null,
                    v.has("sample_rate") ? v.path("sample_rate").asInt() : null,
                    v.has("playtime") ? v.path("playtime").asInt() : null,
                    // 微信自带的语音转文字，可直接当正文
                    text(v, "text"));
        }
        JsonNode vd = it.path("video_item");
        if (vd.isObject()) {
            videoItem = new ILinkTypes.VideoItem(media(vd.path("media")),
                    vd.has("video_size") ? vd.path("video_size").asInt() : null);
        }
        JsonNode f = it.path("file_item");
        if (f.isObject()) {
            fileItem = new ILinkTypes.FileItem(media(f.path("media")),
                    text(f, "file_name"), text(f, "len"));
        }
        return new ILinkTypes.MessageItem(type, textItem, imageItem, voiceItem, videoItem, fileItem);
    }

    private ILinkTypes.MediaInfo media(JsonNode n) {
        if (n == null || !n.isObject()) {
            return null;
        }
        return new ILinkTypes.MediaInfo(text(n, "encrypt_query_param"), text(n, "aes_key"),
                n.has("encrypt_type") ? n.path("encrypt_type").asInt() : null);
    }

    // ------------------------------------------------------------ 发消息

    /**
     * 发一条文本消息。
     *
     * <p>{@code contextToken} 必须是从收到的那条消息里原样带回的值 ——
     * 这是微信判定"能不能给你发"的依据，缺了会被拒。
     *
     * <p>{@code clientId} 用于服务端去重：重试时**必须复用同一个值**，
     * 否则网络抖动重试会产生重复消息。
     */
    public ILinkTypes.SendMessageResponse sendText(String botId, String toUserId,
                                                   String text, String contextToken,
                                                   String clientId) throws IOException, InterruptedException {
        var item = new ILinkTypes.MessageItem(ILinkTypes.ITEM_TYPE_TEXT,
                new ILinkTypes.TextItem(text), null, null, null, null);
        var msg = new ILinkTypes.SendMsg(
                botId, toUserId, clientId,
                ILinkTypes.MSG_TYPE_BOT, ILinkTypes.MSG_STATE_FINISH,
                java.util.List.of(item), contextToken);
        var body = new ILinkTypes.SendMessageRequest(msg, ILinkTypes.BaseInfo.v1());

        JsonNode n = doPost("/ilink/bot/sendmessage", body, Duration.ofSeconds(ILinkTypes.SEND_TIMEOUT_SECONDS));
        return new ILinkTypes.SendMessageResponse(n.path("ret").asInt(0), text(n, "errmsg"));
    }

    /** 发"正在输入"状态。失败不影响主流程，只记日志。 */
    public void sendTyping(String userId, String typingTicket, int status) {
        try {
            var body = new ILinkTypes.SendTypingRequest(userId, typingTicket, status, new ILinkTypes.BaseInfo(null));
            doPost("/ilink/bot/sendtyping", body, Duration.ofSeconds(10));
        } catch (Exception e) {
            // 打字状态是锦上添花，失败绝不能影响消息收发
            log.debug("发送 typing 状态失败（忽略）：{}", e.getMessage());
        }
    }

    /** 取 typing_ticket。 */
    public String getTypingTicket(String userId, String contextToken) {
        try {
            var body = new ILinkTypes.GetConfigRequest(userId, contextToken, new ILinkTypes.BaseInfo(null));
            JsonNode n = doPost("/ilink/bot/getconfig", body, Duration.ofSeconds(10));
            return text(n, "typing_ticket");
        } catch (Exception e) {
            log.debug("获取 typing_ticket 失败（忽略）：{}", e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------ HTTP

    private JsonNode doGet(String url, Duration timeout) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .GET();
        applyHeaders(b);
        HttpResponse<String> resp = http.send(b.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return parse(resp, url);
    }

    private JsonNode doPost(String path, Object body, Duration timeout) throws IOException, InterruptedException {
        String json = MAPPER.writeValueAsString(body);
        String url = baseUrl + path;
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        applyHeaders(b);
        HttpResponse<String> resp = http.send(b.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return parse(resp, url);
    }

    private void applyHeaders(HttpRequest.Builder b) {
        b.header("Content-Type", "application/json");
        // 这三项是协议约定的，缺一不可（核实自 WeClaw 的 setHeaders）
        b.header("AuthorizationType", "ilink_bot_token");
        if (botToken != null && !botToken.isBlank()) {
            b.header("Authorization", "Bearer " + botToken);
        }
        b.header("X-WECHAT-UIN", wechatUin);
    }

    private JsonNode parse(HttpResponse<String> resp, String url) throws IOException {
        int code = resp.statusCode();
        String body = resp.body();
        if (code != 200) {
            // 5xx 是可重试的，4xx 是协议/凭据问题。这里统一抛，由调用方决定要不要重试。
            throw new IOException("微信接口 HTTP " + code + "（" + url + "）：" + abbreviate(body));
        }
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new IOException("微信接口返回的不是 JSON（" + url + "）：" + abbreviate(body), e);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    private static String trimSlash(String s) {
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
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }

    /**
     * 生成 {@code X-WECHAT-UIN}。
     *
     * <p>协议要求是「base64(十进制随机 uint32)」。用 {@link SecureRandom} 而不是
     * {@code Math.random()}：这个值用于标识客户端会话，弱随机可能撞车。
     */
    private static String generateWechatUin() {
        long n = new SecureRandom().nextInt(Integer.MAX_VALUE);
        return Base64.getEncoder().encodeToString(
                Long.toString(n).getBytes(StandardCharsets.UTF_8));
    }
}
