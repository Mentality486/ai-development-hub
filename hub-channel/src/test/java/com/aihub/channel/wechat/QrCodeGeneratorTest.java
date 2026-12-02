package com.aihub.channel.wechat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 二维码生成。
 *
 * <p>这个类解决的是一个具体的显示缺陷：微信 {@code get_bot_qrcode} 返回的
 * {@code qrcode_img_content} 是**要编码进二维码的内容**（liteapp 网页链接），
 * 不是图片。第一版直接把它当 {@code <img src>}，结果是裂图 ——
 * 用户看到的正是"微信登录二维码没显示"。
 *
 * <p>所以这里不只要测"能生成 PNG"，还要测"生成的是有效的、能解码回原文的二维码"。
 */
class QrCodeGeneratorTest {

    /** 真实形态的二维码内容（实测从微信接口拿到的格式）。 */
    private static final String REAL_CONTENT =
            "https://liteapp.weixin.qq.com/q/7GiQu1?qrcode=477b32bb130ca6f34c4aef4e55be701c&bot_type=3";

    @Test
    @DisplayName("能从真实形态的 liteapp 链接生成 PNG")
    void generatesPngFromRealContent() throws Exception {
        byte[] png = QrCodeGenerator.toPng(REAL_CONTENT);
        assertNotNull(png, "应能生成 PNG");
        assertTrue(png.length > 500, "PNG 太小可能是空图，实际 " + png.length + " 字节");

        // 必须是真正可解码的 PNG —— 只检查非空会把"写了个空文件"也当成成功
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(img, "输出的字节应能被解码为图片");
        assertTrue(img.getWidth() > 100 && img.getHeight() > 100,
                "尺寸应在合理范围，实际 " + img.getWidth() + "x" + img.getHeight());
    }

    @Test
    @DisplayName("生成的二维码能被 zxing 解码回原文 —— 扫得出来才算数")
    void generatedQrIsScannable() throws Exception {
        byte[] png = QrCodeGenerator.toPng(REAL_CONTENT);
        assertNotNull(png);

        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        String decoded = decode(img);
        // 这一步是真正的验收：如果二维码画错了（比如把 URL 当图片下载后编码），
        // 解码出来不会是原文。扫码器也会解不出来。
        org.junit.jupiter.api.Assertions.assertEquals(REAL_CONTENT, decoded);
    }

    @Test
    @DisplayName("data URI 前缀正确，前端能直接放进 img src")
    void dataUriFormat() {
        String uri = QrCodeGenerator.toDataUri(REAL_CONTENT);
        assertNotNull(uri);
        assertTrue(uri.startsWith("data:image/png;base64,"), uri.substring(0, Math.min(40, uri.length())));
        // base64 段应该是合法 base64
        String b64 = uri.substring("data:image/png;base64,".length());
        assertTrue(b64.length() > 500);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> java.util.Base64.getDecoder().decode(b64));
    }

    @Test
    @DisplayName("空内容返回 null，由调用方降级显示原文")
    void emptyContentReturnsNull() {
        assertNull(QrCodeGenerator.toPng(null));
        assertNull(QrCodeGenerator.toPng(""));
        assertNull(QrCodeGenerator.toPng("   "));
        assertNull(QrCodeGenerator.toDataUri(""));
    }

    @Test
    @DisplayName("超长内容不抛异常，只返回 null")
    void tooLongContentDoesNotThrow() {
        // 二维码容量有上限。超了应该优雅降级（返回 null 让前端显示原文），
        // 而不是把 500 抛到用户脸上。
        String huge = "x".repeat(20000);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> {
            byte[] png = QrCodeGenerator.toPng(huge);
            // 不强制要求 null（不同纠错等级容量不同），但绝不能抛异常
            assertTrue(png == null || png.length > 0);
        });
    }

    @Test
    @DisplayName("中文内容也能编码（避免字符集问题）")
    void handlesChineseContent() throws Exception {
        String content = "https://example.com/登录?token=中文测试";
        byte[] png = QrCodeGenerator.toPng(content);
        assertNotNull(png);
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        String decoded = decode(img);
        org.junit.jupiter.api.Assertions.assertEquals(content, decoded);
    }

    private String decode(BufferedImage img) throws Exception {
        var source = new com.google.zxing.client.j2se.BufferedImageLuminanceSource(img);
        var bitmap = new com.google.zxing.BinaryBitmap(new com.google.zxing.common.HybridBinarizer(source));
        var hints = new java.util.EnumMap<com.google.zxing.DecodeHintType, Object>(
                com.google.zxing.DecodeHintType.class);
        hints.put(com.google.zxing.DecodeHintType.CHARACTER_SET, "UTF-8");
        return new com.google.zxing.MultiFormatReader().decode(bitmap, hints).getText();
    }
}
