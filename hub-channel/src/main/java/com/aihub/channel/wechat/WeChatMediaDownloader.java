package com.aihub.channel.wechat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 下载并解密微信图片。
 *
 * <p>背景：微信消息里的图片并不是直接给一个可访问的 URL，而是给一个
 * {@code encrypt_query_param} 加一把 AES 密钥，图片本体在 CDN 上且是加密的。
 * 之前 {@code WeChatPoller.extractText} 只把它拼成 {@code "[图片]"} 三个字，
 * 等于告诉模型"用户发了张图"然后什么也不给 —— 用户看到的就是
 * "我说了图，它却说没收到"。
 *
 * <p>协议要点（核实自公开的 iLink 协议整理，非逆向）：
 * <ul>
 *   <li>下载：{@code GET {cdn}/c2c/download?encrypted_query_param=<urlencode>}</li>
 *   <li>加密：AES-128-ECB + PKCS7</li>
 *   <li>密钥两种编码都要兼容 —— {@code base64(16 字节原始密钥)} 和
 *       {@code base64(32 个十六进制字符)}。真实消息里两种都出现过，
 *       只认一种就会解密失败或解出乱码。</li>
 * </ul>
 */
@Component
public class WeChatMediaDownloader {

    private static final Logger log = LoggerFactory.getLogger(WeChatMediaDownloader.class);

    /** 微信媒体 CDN。协议里固定值，不随 baseUrl 变化。 */
    static final String CDN_BASE = "https://novac2c.cdn.weixin.qq.com";

    /** 单张图片上限。超过就不送了 —— 与其把上下文撑爆，不如明确告诉用户。 */
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    /** 送给模型前缩到这个边长。视觉模型对过大图片会先自行缩放，白花 token。 */
    private static final int MAX_EDGE = 1024;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** 一张可直接交给大模型的图片。{@code dataUrl} 形如 {@code data:image/jpeg;base64,...}。 */
    public record Image(String dataUrl, String mime, int width, int height, int bytes) {
    }

    /**
     * 按 {@code image_item} 下载并解码一张图片。
     *
     * @return 可用的图片；下载失败、解密失败、不是图片都返回 null（并记 warn），
     *         因为"一张图取不到"不该让整条消息处理失败
     */
    public Image fetch(ILinkTypes.ImageItem item) {
        if (item == null) {
            return null;
        }
        String param = item.media() == null ? null : item.media().encryptQueryParam();
        if (param == null || param.isBlank()) {
            log.warn("图片消息缺少 encrypt_query_param，无法下载");
            return null;
        }
        // item.aesKey() 是 32 位十六进制直给，优先级高于 media.aesKey()（base64）
        String key = item.aesKey() != null && !item.aesKey().isBlank()
                ? item.aesKey()
                : (item.media() == null ? null : item.media().aesKey());

        try {
            byte[] raw = download(param);
            byte[] plain = decryptIfNeeded(raw, key);
            return toImage(plain);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("微信图片获取失败：{}", e.getMessage());
            return null;
        } catch (RuntimeException e) {
            log.warn("微信图片处理异常：{}", e.getMessage());
            return null;
        }
    }

    private byte[] download(String encryptQueryParam) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(downloadUrl(encryptQueryParam)))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("CDN 返回 HTTP " + resp.statusCode());
        }
        byte[] body = resp.body();
        if (body == null || body.length == 0) {
            throw new IOException("CDN 返回空内容");
        }
        if (body.length > MAX_BYTES) {
            throw new IOException("图片过大（" + body.length + " 字节），已跳过");
        }
        return body;
    }

    static String downloadUrl(String encryptQueryParam) {
        return CDN_BASE + "/c2c/download?encrypted_query_param="
                + URLEncoder.encode(encryptQueryParam, StandardCharsets.UTF_8);
    }

    /**
     * 有密钥就解密。没有密钥按"已经是明文"处理而不是报错 ——
     * 协议里 encrypt_type 缺省时个别消息确实是明文。
     */
    static byte[] decryptIfNeeded(byte[] raw, String aesKey) throws IOException {
        if (aesKey == null || aesKey.isBlank()) {
            return raw;
        }
        byte[] key = decodeKey(aesKey);
        if (key == null) {
            return raw;
        }
        try {
            Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(raw);
        } catch (GeneralSecurityException e) {
            throw new IOException("图片解密失败：" + e.getMessage(), e);
        }
    }

    /**
     * 兼容两种密钥编码。
     *
     * <ol>
     *   <li>32 个十六进制字符（{@code image_item.aeskey} 就是这种，直接给）→ hex 解码</li>
     *   <li>base64 → 16 字节原始密钥</li>
     *   <li>base64 → 32 个十六进制字符（官方出站实现用的就是这种）→ 再 hex 解码</li>
     * </ol>
     */
    static byte[] decodeKey(String aesKey) {
        String k = aesKey.trim();
        if (k.matches("[0-9a-fA-F]{32}")) {
            return hex(k);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(k);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (decoded.length == 16) {
            return decoded;
        }
        if (decoded.length == 32) {
            String asText = new String(decoded, StandardCharsets.US_ASCII);
            if (asText.matches("[0-9a-fA-F]{32}")) {
                return hex(asText);
            }
        }
        log.warn("图片密钥长度异常（{} 字节），按明文处理", decoded.length);
        return null;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** 解码 → 必要时缩小 → 转 JPEG → data URL。不是图片就抛异常。 */
    static Image toImage(byte[] data) throws IOException {
        BufferedImage src = ImageIO.read(new ByteArrayInputStream(data));
        if (src == null) {
            throw new IOException("下载到的内容不是可识别的图片（" + data.length + " 字节）");
        }
        BufferedImage target = src;
        int w = src.getWidth();
        int h = src.getHeight();
        int edge = Math.max(w, h);
        if (edge > MAX_EDGE) {
            double scale = (double) MAX_EDGE / edge;
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            target = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = target.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src, 0, 0, nw, nh, null);
            } finally {
                g.dispose();
            }
            w = nw;
            h = nh;
        } else if (src.getType() != BufferedImage.TYPE_INT_RGB) {
            // JPEG 不支持透明通道，先转一次避免 ImageIO 写出失败
            target = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = target.createGraphics();
            try {
                g.drawImage(src, 0, 0, null);
            } finally {
                g.dispose();
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(target, "jpg", out)) {
            throw new IOException("图片转码失败");
        }
        byte[] jpg = out.toByteArray();
        String dataUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpg);
        log.info("微信图片已就绪：{}x{} {}KB", w, h, jpg.length / 1024);
        return new Image(dataUrl, "image/jpeg", w, h, jpg.length);
    }

    /** 供排障用：把原始 JSON 片段打出来，便于确认字段名是否变了。 */
    static String describe(JsonNode imageItem) {
        if (imageItem == null || imageItem.isMissingNode()) {
            return "{}";
        }
        try {
            return new ObjectMapper().writeValueAsString(imageItem);
        } catch (Exception e) {
            return imageItem.toString();
        }
    }
}
