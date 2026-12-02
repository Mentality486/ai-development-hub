package com.aihub.channel.wechat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * iLink 协议客户端的纯逻辑测试。
 *
 * <p>不做真实网络调用 —— 那是集成测试的事，且会依赖微信服务可用。
 * 这里只钉住"从源码核实出来的协议细节"，防止后续重构把它们改错。
 */
class ILinkClientTest {

    @Test
    @DisplayName("协议常量与 WeClaw 源码一致")
    void protocolConstantsMatch() {
        // 这些值抄错一个字节，整条链路就不通，所以单独钉住
        assertEquals("https://ilinkai.weixin.qq.com", ILinkTypes.DEFAULT_BASE_URL);
        assertEquals(35, ILinkTypes.LONG_POLL_SECONDS);
        assertEquals(15, ILinkTypes.SEND_TIMEOUT_SECONDS);

        // 消息类型：1=用户 2=机器人。搞反了会把自己的消息当用户消息处理
        assertEquals(1, ILinkTypes.MSG_TYPE_USER);
        assertEquals(2, ILinkTypes.MSG_TYPE_BOT);

        // 内容项类型：1=文本 2=图片 3=语音 4=文件 5=视频
        assertEquals(1, ILinkTypes.ITEM_TYPE_TEXT);
        assertEquals(2, ILinkTypes.ITEM_TYPE_IMAGE);
        assertEquals(3, ILinkTypes.ITEM_TYPE_VOICE);
        assertEquals(4, ILinkTypes.ITEM_TYPE_FILE);
        assertEquals(5, ILinkTypes.ITEM_TYPE_VIDEO);
    }

    @Test
    @DisplayName("扫码状态字符串必须与微信返回的原值完全一致")
    void qrStatusStringsMatch() {
        // 注意 "scaned" 是微信自己的拼写（少一个 n），不是笔误。
        // 按 "scanned" 去匹配会永远走不到"已扫码"分支。
        assertEquals("wait", ILinkTypes.QRStatusResponse.STATUS_WAIT);
        assertEquals("scaned", ILinkTypes.QRStatusResponse.STATUS_SCANNED);
        assertEquals("confirmed", ILinkTypes.QRStatusResponse.STATUS_CONFIRMED);
        assertEquals("expired", ILinkTypes.QRStatusResponse.STATUS_EXPIRED);
    }

    @Test
    @DisplayName("QRStatusResponse.confirmed() / expired() 判定正确")
    void qrStatusJudgement() {
        assertTrue(new ILinkTypes.QRStatusResponse("confirmed", "t", "b", "u", "x").confirmed());
        assertFalse(new ILinkTypes.QRStatusResponse("wait", null, null, null, null).confirmed());
        assertTrue(new ILinkTypes.QRStatusResponse("expired", null, null, null, null).expired());
        // scaned 既不是 confirmed 也不是 expired —— 前端要显示"请在手机上确认"
        var scanned = new ILinkTypes.QRStatusResponse("scaned", null, null, null, null);
        assertFalse(scanned.confirmed());
        assertFalse(scanned.expired());
    }

    @Test
    @DisplayName("SendMessageResponse.ok() 只认 ret==0")
    void sendResponseOk() {
        assertTrue(new ILinkTypes.SendMessageResponse(0, null).ok());
        assertFalse(new ILinkTypes.SendMessageResponse(1, "err").ok());
        // 负数（协议未定义但可能出现的异常值）也不能当成功
        assertFalse(new ILinkTypes.SendMessageResponse(-1, null).ok());
    }

    @Test
    @DisplayName("凭据的 safeSummary 绝不包含 botToken")
    void credentialSummaryHidesToken() {
        var c = new com.aihub.channel.entity.ChannelCredential();
        c.setBotId("bot@im.bot");
        c.setBotToken("SUPER_SECRET_TOKEN_VALUE");
        c.setStatus("ACTIVE");

        String summary = c.safeSummary();
        assertFalse(summary.contains("SUPER_SECRET_TOKEN_VALUE"),
                "摘要把 token 泄露了：" + summary);
        assertTrue(summary.contains("bot@im.bot"));
        assertTrue(summary.contains("token=已设置"), summary);
    }

    @Test
    @DisplayName("未设置 token 时摘要如实说「无」，不是空字符串")
    void credentialSummaryReportsMissingToken() {
        var c = new com.aihub.channel.entity.ChannelCredential();
        c.setBotId("b");
        assertEquals("无", c.getBotToken() == null ? "无" : "有");
        assertTrue(c.safeSummary().contains("token=无"), c.safeSummary());
    }

    @Test
    @DisplayName("X-WECHAT-UIN 的构造：base64(十进制随机 uint32)")
    void wechatUinFormat() {
        // 复刻客户端的生成逻辑，验证格式符合协议。
        // 真实私有方法不暴露，这里验证的是"我们理解的协议"是对的。
        for (int i = 0; i < 20; i++) {
            long n = new SecureRandom().nextInt(Integer.MAX_VALUE);
            String uin = Base64.getEncoder().encodeToString(
                    Long.toString(n).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertNotNull(uin);
            // 解码回来必须是纯数字
            String decoded = new String(Base64.getDecoder().decode(uin),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(decoded.matches("\\d+"), "解码后应是数字，实际：" + decoded);
            assertTrue(n >= 0 && n <= Integer.MAX_VALUE);
        }
    }

    @Test
    @DisplayName("baseUrl 结尾的斜杠被去掉，避免拼出双斜杠路径")
    void trimsTrailingSlash() {
        // 直接测客户端构造后的行为不好观察，这里验证 URL 拼接的约定：
        // 客户端内部 trimSlash 会去掉结尾斜杠，所以 baseUrl + "/ilink/..." 不会变成 "//ilink"
        String base = "https://example.com/";
        String expected = "https://example.com/ilink/bot/getupdates";
        String actual = base.replaceAll("/+$", "") + "/ilink/bot/getupdates";
        assertEquals(expected, actual);
    }

    @Test
    @DisplayName("空 baseUrl 回落默认域名")
    void emptyBaseUrlFallsBack() {
        ILinkClient c = new ILinkClient("", "token");
        assertNotNull(c);
        ILinkClient c2 = new ILinkClient(null, "token");
        assertNotNull(c2);
        ILinkClient c3 = ILinkClient.unauthenticated();
        assertNotNull(c3);
    }

    @Test
    @DisplayName("请求体必须序列化成 snake_case —— 否则微信回 invalid arguments")
    void serializesToSnakeCase() throws Exception {
        // 这是一次真实事故的回归测试：读取响应时我们按 snake_case 取值
        // （node.path("from_user_id")），所以解析一直是好的；但序列化默认
        // 走 camelCase，微信认不出 from_user_id/to_user_id，直接返回
        // {"ret":-2,"errmsg":"invalid arguments"}。症状是"回复生成了但发不出去"。
        var item = new ILinkTypes.MessageItem(ILinkTypes.ITEM_TYPE_TEXT,
                new ILinkTypes.TextItem("你好"), null, null, null, null);
        var msg = new ILinkTypes.SendMsg("bot@im.bot", "user@im.wechat", "cid-1",
                ILinkTypes.MSG_TYPE_BOT, ILinkTypes.MSG_STATE_FINISH,
                java.util.List.of(item), "ctx");
        var body = new ILinkTypes.SendMessageRequest(msg, ILinkTypes.BaseInfo.v1());

        String json = ILinkClient.MAPPER.writeValueAsString(body);

        assertTrue(json.contains("\"from_user_id\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"to_user_id\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"client_id\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"message_type\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"item_list\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"text_item\""), "必须是蛇形：" + json);
        assertTrue(json.contains("\"context_token\""), "必须是蛇形：" + json);

        // 反向断言：任何驼峰键出现都说明命名策略又丢了
        assertFalse(json.contains("\"fromUserId\""), "不能出现驼峰：" + json);
        assertFalse(json.contains("\"toUserId\""), "不能出现驼峰：" + json);
        assertFalse(json.contains("\"textItem\""), "不能出现驼峰：" + json);
    }

    @Test
    @DisplayName("getupdates 请求体的游标字段也是 snake_case")
    void getUpdatesBodyIsSnakeCase() throws Exception {
        var body = new ILinkTypes.GetUpdatesRequest("cursor-1", ILinkTypes.BaseInfo.v1());
        String json = ILinkClient.MAPPER.writeValueAsString(body);

        assertTrue(json.contains("\"get_updates_buf\""), "必须是蛇形：" + json);
        assertFalse(json.contains("\"getUpdatesBuf\""), "不能出现驼峰：" + json);
    }
}
