package com.aihub.system.tool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UrlGuard 的判据测试。
 *
 * <p>这些用例的意义不在"跑通"，而在钉住每一条绕过路径：云主机元数据、
 * IPv4 映射的 IPv6、十进制整数写法、尾点主机名。每一条都是真实存在的
 * SSRF 绕法，少一条就等于那一条还能用。
 */
class UrlGuardTest {

    private static void allowed(String url) {
        assertNull(UrlGuard.check(url), "应当允许：" + url);
    }

    private static void denied(String url) {
        String why = UrlGuard.check(url);
        assertNotEquals(null, why, "应当拒绝但被放行了：" + url);
        assertTrue(why != null && !why.isBlank(), "拒绝时要给人看的原因：" + url);
    }

    @Test
    @DisplayName("公网地址正常放行")
    void publicAddressesPass() {
        allowed("https://cn.bing.com/search?q=java");
        allowed("http://wttr.in/Changzhou?format=3");
        // 有公网 IP 字面量也应当放行，否则守卫就成了"只许域名"
        allowed("https://1.1.1.1/");
    }

    @Test
    @DisplayName("只有 http/https 能过，file 之类一律拒")
    void onlyHttpSchemes() {
        denied("file:///etc/passwd");
        denied("gopher://127.0.0.1:6379/_INFO");
        denied("jar:http://example.com/a.jar!/");
        denied("ftp://example.com/a.txt");
        denied("javascript:alert(1)");
    }

    @Test
    @DisplayName("本机回环的三种写法都挡：IP、名字、带尾点的名字")
    void loopbackIsBlocked() {
        denied("http://127.0.0.1:18080/api/health");
        denied("http://127.0.0.2/");
        denied("http://localhost:15173/");
        denied("http://LocalHost/");
        // DNS 尾点写法与不带点等价，一个点不能成为绕过手段
        denied("http://localhost./");
        denied("http://[::1]:18080/");
    }

    @Test
    @DisplayName("私网段全挡：10/8、172.16/12、192.168/16")
    void privateRangesAreBlocked() {
        denied("http://10.0.0.1/");
        denied("http://172.16.5.4/");
        denied("http://172.31.255.254/");
        denied("http://192.168.1.1/");
        // 172.32 已经出了 172.16/12，是公网地址，不该误伤
        allowed("http://172.32.0.1/");
    }

    @Test
    @DisplayName("云主机元数据地址必挡 —— 这是提示词注入最想拿的东西")
    void cloudMetadataIsBlocked() {
        denied("http://169.254.169.254/latest/meta-data/iam/security-credentials/");
        denied("http://[fe80::1]/");
    }

    @Test
    @DisplayName("IPv4 映射的 IPv6 要按 IPv4 再判一次")
    void ipv4MappedIpv6IsUnwrapped() {
        // 只按 IPv6 判的话 ::ffff:127.0.0.1 看起来是个"公网 v6 地址"
        denied("http://[::ffff:127.0.0.1]/");
        denied("http://[::ffff:169.254.169.254]/");
        denied("http://[::ffff:10.0.0.1]/");
    }

    @Test
    @DisplayName("IPv6 唯一本地地址 fc00::/7 也要挡（Java 不认这一段）")
    void ipv6UniqueLocalIsBlocked() {
        denied("http://[fc00::1]/");
        denied("http://[fd12:3456:789a::1]/");
    }

    @Test
    @DisplayName("运营商级 NAT 100.64/10 与 0/8、240/4 都算内网")
    void specialRangesAreBlocked() {
        denied("http://100.64.0.1/");
        denied("http://100.127.255.254/");
        // 100.128 已出 100.64/10，是公网
        allowed("http://100.128.0.1/");
        denied("http://0.0.0.0/");
        denied("http://240.0.0.1/");
    }

    @Test
    @DisplayName("空、乱码、没有主机名的都不放行")
    void malformedInputIsRejected() {
        denied(null);
        denied("");
        denied("   ");
        denied("http://");
        denied("http:///path");
        denied("不是网址");
    }

    @Test
    @DisplayName("解析不了的域名不放行 —— 内网主机名正是这样解析不出来的")
    void unresolvableHostIsRejected() {
        denied("http://this-host-should-not-exist-aihub.invalid/");
    }

    @Test
    @DisplayName("HTTP 客户端自己不能跟随重定向 —— 否则守卫形同虚设")
    void clientDoesNotFollowRedirects() throws Exception {
        // 这条用例是补上一个真实的测试缺口：只测 nextHop() 的话，
        // 把 Redirect.NEVER 改回 Redirect.NORMAL 全部用例照样绿，
        // 而 SSRF 的绕行路线已经重新打开（客户端自己去跟，
        // 跳转目标根本不经过 nextHop）。
        // 所以要直接钉住客户端的行为本身。
        WebTools tools = new WebTools(new com.fasterxml.jackson.databind.ObjectMapper());
        java.lang.reflect.Method m = WebTools.class.getDeclaredMethod("http", String.class);
        m.setAccessible(true);
        // 注意：m.invoke(tools, null) 会被当成"无参调用"而报
        // wrong number of arguments —— 单参数的反射调用要显式包成数组。
        java.net.http.HttpClient client =
                (java.net.http.HttpClient) m.invoke(tools, new Object[]{null});
        assertSame(java.net.http.HttpClient.Redirect.NEVER, client.followRedirects(),
                "客户端必须关掉自动跟随，重定向交给 get() 逐跳过守卫");
    }

    @Test
    @DisplayName("重定向的落点要逐跳过守卫")
    void redirectHopsAreChecked() {
        // 公网跳公网：放行
        assertTrue(WebTools.nextHop("https://example.com/a", "https://example.com/b") != null);
        // 相对路径要能解析成绝对地址
        assertTrue(WebTools.nextHop("https://example.com/a/b", "/c") != null);
        // 公网跳内网：拒 —— 这就是 Redirect.NORMAL 时代能绕过去的那一招
        assertNull(WebTools.nextHop("https://example.com/a", "http://169.254.169.254/"));
        assertNull(WebTools.nextHop("https://example.com/a", "http://127.0.0.1:18080/"));
        assertNull(WebTools.nextHop("https://example.com/a", "file:///etc/passwd"));
        // 没有 Location 或解析不了，也不跟
        assertNull(WebTools.nextHop("https://example.com/a", null));
        assertNull(WebTools.nextHop("https://example.com/a", "   "));
    }
}
