package com.aihub.channel.wechat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 微信图片的下载与解密。
 *
 * <p>这组用例的价值在于：真实图片消息只有用户手动发过来才会出现，
 * 而"解密失败"的表现是解出一堆乱码、然后被当成非图片丢掉 ——
 * 从日志上看和"没收到图"一模一样。所以密钥解码的两种编码必须在这里钉死。
 */
class WeChatMediaDownloaderTest {

    /** 16 字节原始密钥。 */
    private static final byte[] RAW_KEY = new byte[]{
            0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
            (byte) 0x88, (byte) 0x99, (byte) 0xaa, (byte) 0xbb,
            (byte) 0xcc, (byte) 0xdd, (byte) 0xee, (byte) 0xff};

    private static final String RAW_HEX = "00112233445566778899aabbccddeeff";

    @Test
    @DisplayName("密钥：32 位十六进制直给")
    void decodesPlainHexKey() {
        assertArrayEquals(RAW_KEY, WeChatMediaDownloader.decodeKey(RAW_HEX));
        // 大写也要认
        assertArrayEquals(RAW_KEY, WeChatMediaDownloader.decodeKey(RAW_HEX.toUpperCase()));
    }

    @Test
    @DisplayName("密钥：base64(16 字节原始密钥)")
    void decodesBase64RawKey() {
        String b64 = Base64.getEncoder().encodeToString(RAW_KEY);
        assertArrayEquals(RAW_KEY, WeChatMediaDownloader.decodeKey(b64));
    }

    @Test
    @DisplayName("密钥：base64(32 个十六进制字符) —— 官方出站实现用这种")
    void decodesBase64HexKey() {
        String b64 = Base64.getEncoder()
                .encodeToString(RAW_HEX.getBytes(StandardCharsets.US_ASCII));
        assertArrayEquals(RAW_KEY, WeChatMediaDownloader.decodeKey(b64));
    }

    @Test
    @DisplayName("密钥形状不对时返回 null，由调用方按明文处理")
    void rejectsUnknownKeyShape() {
        assertNull(WeChatMediaDownloader.decodeKey("不是 base64"));
        assertNull(WeChatMediaDownloader.decodeKey(
                Base64.getEncoder().encodeToString(new byte[]{1, 2, 3})));
    }

    @Test
    @DisplayName("能解开 AES-128-ECB/PKCS7 密文")
    void decryptsAesEcb() throws Exception {
        byte[] plain = "hello 微信".getBytes(StandardCharsets.UTF_8);
        Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(RAW_KEY, "AES"));
        byte[] cipher = c.doFinal(plain);

        byte[] out = WeChatMediaDownloader.decryptIfNeeded(cipher, RAW_HEX);

        assertArrayEquals(plain, out);
    }

    @Test
    @DisplayName("没有密钥时按明文原样返回，而不是报错丢掉")
    void passesThroughWhenNoKey() throws Exception {
        byte[] data = "not encrypted".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(data, WeChatMediaDownloader.decryptIfNeeded(data, null));
        assertArrayEquals(data, WeChatMediaDownloader.decryptIfNeeded(data, "  "));
    }

    @Test
    @DisplayName("能识别并转码真实图片字节")
    void turnsBytesIntoDataUrl() throws Exception {
        BufferedImage img = new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);

        WeChatMediaDownloader.Image out = WeChatMediaDownloader.toImage(png.toByteArray());

        assertNotNull(out);
        assertEquals("image/jpeg", out.mime());
        assertTrue(out.dataUrl().startsWith("data:image/jpeg;base64,"));
        assertEquals(8, out.width());
        assertEquals(6, out.height());
    }

    @Test
    @DisplayName("不是图片的字节（例如 CDN 返回一段 JSON 错误）不会被当成图")
    void rejectsNonImageBytes() {
        byte[] junk = "{\"ret\":-1,\"errmsg\":\"nope\"}".getBytes(StandardCharsets.UTF_8);
        assertThrows(Exception.class, () -> WeChatMediaDownloader.toImage(junk),
                "CDN 返回的错误 JSON 不能被当成图片送进模型");
    }

    @Test
    @DisplayName("超大图片会先缩小，避免白花 token")
    void downscalesLargeImage() throws Exception {
        BufferedImage big = new BufferedImage(3000, 1500, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(big, "png", png);

        WeChatMediaDownloader.Image out = WeChatMediaDownloader.toImage(png.toByteArray());

        // MAX_EDGE = 1024，长边必须收到 1024
        assertEquals(1024, Math.max(out.width(), out.height()));
    }
}
