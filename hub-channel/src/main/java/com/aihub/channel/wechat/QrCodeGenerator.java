package com.aihub.channel.wechat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 二维码生成：把一段文本画成 PNG，返回 data URI 给前端直接 {@code <img src>}。
 *
 * <p><b>为什么需要这一步</b>：微信 {@code get_bot_qrcode} 返回的
 * {@code qrcode_img_content} 不是图片，而是<b>要编码进二维码的内容</b> ——
 * 形如 {@code https://liteapp.weixin.qq.com/q/7GiQu1?qrcode=xxx&bot_type=3}。
 *
 * <p>这个 URL 用浏览器打开是个网页，不是图片；直接当 {@code <img src>} 会显示裂图。
 * 实测确认过：该 URL 返回 {@code Content-Type: text/html}。
 *
 * <p>WeClaw 的做法是用 {@code qrterminal.GenerateWithConfig(qr.QRCodeImgContent, ...)}
 * 在终端里画出来（核实自 {@code cmd/start.go:341}）。我们是在 Web 界面上，
 * 所以要用图形库画成 PNG。
 *
 * <p><b>为什么在服务端生成而不是前端用 JS 库</b>：前端加一个二维码库要多几十 KB
 * 且要额外处理 CSP；服务端用 zxing（Java 生态标准库）几行就够，还能顺便控制
 * 纠错等级与留白。
 */
public final class QrCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(QrCodeGenerator.class);

    /** 输出边长（像素）。360 在手机上扫足够清晰，也不至于撑爆页面。 */
    private static final int SIZE = 360;

    /** 二维码四周留白。微信的扫码器对过窄的白边不友好，给足 2 模块。 */
    private static final int MARGIN = 2;

    private QrCodeGenerator() {
    }

    /**
     * 生成 PNG 的 data URI。
     *
     * @param content 要编码的内容（微信返回的 qrcode_img_content）
     * @return 形如 {@code data:image/png;base64,...}；生成失败返回 null
     */
    public static String toDataUri(String content) {
        byte[] png = toPng(content);
        if (png == null) {
            return null;
        }
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
    }

    /** 生成 PNG 字节。失败返回 null（调用方应据此降级显示原文）。 */
    public static byte[] toPng(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            // 中等纠错：手机上扫码时常见反光/倾斜，M 级能容忍约 15% 遮挡，
            // 又不像 H 级那样把码点撑得过大。
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.MARGIN, MARGIN);

            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, SIZE, SIZE, hints);

            BufferedImage image = new BufferedImage(matrix.getWidth(), matrix.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            for (int x = 0; x < matrix.getWidth(); x++) {
                for (int y = 0; y < matrix.getHeight(); y++) {
                    // 白底黑点：二维码规范要求深色模块为前景
                    image.setRGB(x, y, matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "PNG", out);
            return out.toByteArray();
        } catch (WriterException e) {
            // 内容过长会走到这里。如实记日志，调用方降级显示原文 ——
            // 用户至少还能手动处理，而不是面对一张裂图。
            log.warn("生成二维码失败：{}", e.getMessage());
            return null;
        } catch (IOException e) {
            log.warn("二维码编码为 PNG 失败：{}", e.getMessage());
            return null;
        }
    }
}
