package com.aihub.channel.wechat;

import java.util.List;

/**
 * iLink（微信 ClawBot）协议的数据结构。
 *
 * <p>字段名与 JSON 键严格对应协议，<b>不要改名</b> —— 这些不是我们发明的，
 * 是微信服务端约定的。核实来源：WeClaw 的 {@code ilink/types.go}（MIT），
 * 本项目按其描述的协议用 Java 重写，未复制其代码。
 *
 * <p>用 record 而不是可变类：这些对象只做传输载体，建好就不该改。
 */
public final class ILinkTypes {

    private ILinkTypes() {
    }

    /** 基址。登录响应里会返回 baseurl，之后以它为准。 */
    public static final String DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com";

    /** 长轮询超时。协议默认 35 秒，服务端可能返回更短的值。 */
    public static final int LONG_POLL_SECONDS = 35;

    /** 单次请求超时。 */
    public static final int SEND_TIMEOUT_SECONDS = 15;

    // ------------------------------------------------------------ 消息类型

    public static final int MSG_TYPE_NONE = 0;
    public static final int MSG_TYPE_USER = 1;
    public static final int MSG_TYPE_BOT = 2;

    public static final int MSG_STATE_NEW = 0;
    public static final int MSG_STATE_GENERATING = 1;
    public static final int MSG_STATE_FINISH = 2;

    public static final int ITEM_TYPE_NONE = 0;
    public static final int ITEM_TYPE_TEXT = 1;
    public static final int ITEM_TYPE_IMAGE = 2;
    public static final int ITEM_TYPE_VOICE = 3;
    public static final int ITEM_TYPE_FILE = 4;
    public static final int ITEM_TYPE_VIDEO = 5;

    public static final int TYPING_STATUS_TYPING = 1;
    public static final int TYPING_STATUS_CANCEL = 2;

    // ------------------------------------------------------------ 登录

    /** 取二维码的响应。{@code qrcodeImgContent} 可能是图片内容，也可能是 URL。 */
    public record QRCodeResponse(String qrcode, String qrcodeImgContent) {
    }

    /**
     * 扫码状态。
     *
     * <p>status 取值：{@code wait}（未扫）/ {@code scaned}（已扫待确认）/
     * {@code confirmed}（已确认）/ {@code expired}（过期）。
     * confirmed 时才带下面四个凭据字段。
     */
    public record QRStatusResponse(String status, String botToken, String ilinkBotId,
                                   String baseUrl, String ilinkUserId) {
        public static final String STATUS_WAIT = "wait";
        public static final String STATUS_SCANNED = "scaned";
        public static final String STATUS_CONFIRMED = "confirmed";
        public static final String STATUS_EXPIRED = "expired";

        public boolean confirmed() {
            return STATUS_CONFIRMED.equals(status);
        }

        public boolean expired() {
            return STATUS_EXPIRED.equals(status);
        }
    }

    /** 登录凭据。持久化后供后续所有请求使用。 */
    public record Credentials(String botToken, String ilinkBotId, String baseUrl, String ilinkUserId) {
    }

    // ------------------------------------------------------------ 拉消息

    public record BaseInfo(String channelVersion) {
        public static BaseInfo v1() {
            return new BaseInfo("1.0.0");
        }
    }

    public record GetUpdatesRequest(String getUpdatesBuf, BaseInfo baseInfo) {
    }

    /** getupdates 的响应。{@code getUpdatesBuf} 是下一次的游标，必须持久化。 */
    public record GetUpdatesResponse(int ret, Integer errcode, String errmsg,
                                     List<WeixinMessage> msgs, String getUpdatesBuf,
                                     Integer longpollingTimeoutMs) {
    }

    /**
     * 一条微信消息。
     *
     * <p>{@code fromUserId} 就是发送者 —— 这正是 WeClaw 的 HTTP 模式拿不到的东西，
     * 自研之后直接有了，所以会话能真正按人隔离。
     *
     * <p>{@code contextToken} 必须在回消息时原样带回，否则微信会拒。
     */
    public record WeixinMessage(int seq, Long messageId, String fromUserId, String toUserId,
                                int messageType, int messageState, List<MessageItem> itemList,
                                String contextToken) {
    }

    /** 消息里的一个内容项。按 type 取对应的字段。 */
    public record MessageItem(int type, TextItem textItem, ImageItem imageItem,
                              VoiceItem voiceItem, VideoItem videoItem, FileItem fileItem) {
    }

    public record TextItem(String text) {
    }

    /**
     * 媒体引用。
     *
     * <p>{@code encryptQueryParam} 是下载凭证（拼到 CDN 的 download 接口上），
     * {@code aesKey} 是解密用的密钥（两种编码都有，见 WeChatMediaDownloader#decodeKey）。
     */
    public record MediaInfo(String encryptQueryParam, String aesKey, Integer encryptType) {
    }

    /**
     * 图片。
     *
     * <p>{@code aesKey} 是 32 位十六进制直给的那种，优先级高于 {@code media.aesKey()}。
     */
    public record ImageItem(String url, MediaInfo media, String aesKey, Integer midSize) {
    }

    /** 语音。{@code text} 是微信自带的语音转文字，可直接当正文用。 */
    public record VoiceItem(MediaInfo media, Integer voiceSize, Integer encodeType,
                            Integer bitsPerSample, Integer sampleRate, Integer playtime, String text) {
    }

    public record VideoItem(MediaInfo media, Integer videoSize) {
    }

    public record FileItem(MediaInfo media, String fileName, String len) {
    }

    // ------------------------------------------------------------ 发消息

    public record SendMessageRequest(SendMsg msg, BaseInfo baseInfo) {
    }

    public record SendMsg(String fromUserId, String toUserId, String clientId,
                          int messageType, int messageState, List<MessageItem> itemList,
                          String contextToken) {
    }

    public record SendMessageResponse(int ret, String errmsg) {
        public boolean ok() {
            return ret == 0;
        }
    }

    // ------------------------------------------------------------ typing

    public record GetConfigRequest(String ilinkUserId, String contextToken, BaseInfo baseInfo) {
    }

    public record GetConfigResponse(int ret, String errmsg, String typingTicket) {
    }

    public record SendTypingRequest(String ilinkUserId, String typingTicket, int status, BaseInfo baseInfo) {
    }

    public record SendTypingResponse(int ret, String errmsg) {
    }
}
