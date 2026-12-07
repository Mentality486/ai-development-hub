package com.aihub.system.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 大模型调用失败的说明文字。
 *
 * <p>修复前这里是 {@code e.getMessage()}，而 {@code ConnectException} 的
 * getMessage() 就是 null —— "网关没起"这种最常见故障在日志里只剩一个 null。
 */
class LlmFailureReasonTest {

    private static String reason(Throwable e, String url) throws Exception {
        Method m = LlmClient.class.getDeclaredMethod("reason", Throwable.class, String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, e, url);
    }

    private static final String URL = "http://127.0.0.1:3425/v1/chat/completions";

    @Test
    @DisplayName("ConnectException 的 message 是 null，但说明里必须给出地址")
    void connectExceptionExplainsUrl() throws Exception {
        var e = new ConnectException();
        // 先确认前提：这个异常的 message 确实是 null，否则这个用例是空的
        org.junit.jupiter.api.Assertions.assertNull(e.getMessage());
        String r = reason(e, URL);
        assertFalse(r.contains("null"), "不能把 null 写进说明：" + r);
        assertTrue(r.contains("127.0.0.1:3425"), "要说清连不上哪儿：" + r);
    }

    @Test
    @DisplayName("连接超时说超时，不是笼统的失败")
    void connectTimeoutIsDistinct() throws Exception {
        String r = reason(new HttpConnectTimeoutException("x"), URL);
        assertTrue(r.contains("超时"), r);
        assertTrue(r.contains("3425"), r);
    }

    @Test
    @DisplayName("响应超时和连接超时分开说")
    void requestTimeoutIsDistinct() throws Exception {
        String r = reason(new HttpTimeoutException("x"), URL);
        assertTrue(r.contains("超时"), r);
    }

    @Test
    @DisplayName("域名解析失败给出原始信息")
    void unknownHostKeepsDetail() throws Exception {
        String r = reason(new UnknownHostException("no-such-host.invalid"), URL);
        assertTrue(r.contains("no-such-host.invalid"), r);
    }

    @Test
    @DisplayName("普通异常保留原 message")
    void plainExceptionKeepsMessage() throws Exception {
        String r = reason(new IllegalStateException("磁盘满了"), URL);
        assertTrue(r.contains("磁盘满了"), r);
    }

    @Test
    @DisplayName("连 message 都没有的异常也不能只输出 null")
    void messageLessExceptionStillSaysSomething() throws Exception {
        String r = reason(new RuntimeException(), URL);
        assertFalse(r.contains("null"), r);
        assertTrue(r.contains("RuntimeException"), r);
    }
}
