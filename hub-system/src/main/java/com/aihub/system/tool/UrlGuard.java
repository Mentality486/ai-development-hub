package com.aihub.system.tool;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * 抓网址之前先问一句"这个地址该不该抓"。
 *
 * <p><b>为什么需要它</b>：{@code fetch_url} 的 URL 是模型给的，而模型的输入来自用户消息、
 * 网页正文、搜索结果。也就是说一条精心构造的提示词可以让它去抓
 * {@code http://169.254.169.254/latest/meta-data/}（云主机元数据，里面是临时凭据），
 * 或者 {@code http://127.0.0.1:18080/api/...}（本机自己的管理接口）。
 * 抓回来的内容还会原样进模型上下文再回给用户 —— 这是一条完整的外泄链路。
 *
 * <p>修复前的检查只有一句 {@code url.startsWith("http://")}，只挡住了
 * {@code file://} 这类协议，对内网地址完全没有概念。
 *
 * <p><b>能挡什么、不能挡什么</b>：
 * <ul>
 *   <li>挡得住：字面量内网 IP、解析到内网的域名、回环名、云元数据地址、
 *       各种 IPv4/IPv6 变体（十进制整数、IPv4-mapped IPv6 等）。</li>
 *   <li>挡不住：DNS rebinding —— 校验时域名解析到公网，建立连接时再解析到内网。
 *       要彻底关掉这个窗口得"按 IP 连接、单独发 Host 头"，那会让 TLS 证书校验
 *       需要自定义 SNI 处理，代价远大于收益。这里如实留一个已知缺口，
 *       而不是假装已经关上了。</li>
 * </ul>
 *
 * <p>返回 {@code null} 表示可以抓；否则返回一句给人看的中文原因。
 * 用返回值而不是抛异常，是因为调用方要把它当成工具结果回给模型 ——
 * 模型需要读到"为什么不行"才能换个做法。
 */
public final class UrlGuard {

    /** IPv4 里属于运营商级 NAT 的段（100.64.0.0/10），{@link InetAddress} 不认为它是内网。 */
    private static final int CGNAT_FIRST = 100;
    private static final int CGNAT_SECOND_MIN = 64;
    private static final int CGNAT_SECOND_MAX = 127;

    private UrlGuard() {
    }

    /**
     * 检查一个网址能不能抓。
     *
     * @return {@code null} 表示可以；否则是不能抓的原因
     */
    public static String check(String url) {
        if (url == null || url.isBlank()) {
            return "网址是空的。";
        }
        URI u;
        try {
            u = URI.create(url.trim());
        } catch (RuntimeException e) {
            return "这个网址格式不对，解析不了：" + url;
        }
        String scheme = u.getScheme();
        if (scheme == null) {
            return "只支持 http/https 网址。你给的是：" + url;
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            // 这里挡的是 file://、gopher://、jar: 之类，
            // 它们能读到本地文件或者构造奇怪的协议交互。
            return "只支持 http/https 网址。你给的是：" + url;
        }
        String host = u.getHost();
        if (host == null || host.isBlank()) {
            return "这个网址里没有主机名：" + url;
        }
        return checkHost(host, url);
    }

    /** 拆出来单独可见，便于直接对主机名做断言而不必拼完整 URL。 */
    static String checkHost(String host, String url) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        // 回环名先挡掉：就算本机 hosts 把它指到别处也不该放行，
        // 因为这类名字出现在用户请求里本身就没有正当用途。
        //
        // 这里刻意不处理"尾点"写法（localhost.）。实测（JDK 21 的
        // InetAddress.getByName）它会被 DNS 解析成 127.0.0.1，随后走
        // 下面的 isLoopbackAddress 分支被拒；就算解析不了也是"解析不了
        // 这个域名"被拒。两条路都挡得住，多写一段剥点的代码只是多一段
        // 永远不会走到的分支 —— 而不会被走到的防御代码，比没有更糟：
        // 它让人以为那里有保护。
        if ("localhost".equals(h) || h.endsWith(".localhost")) {
            return blocked(url, host, "本机回环名");
        }

        InetAddress literal = parseLiteral(h);
        if (literal != null) {
            String why = addressProblem(literal);
            return why == null ? null : blocked(url, host, why);
        }

        InetAddress[] all;
        try {
            all = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            // 解析不了就不抓。这里不放过"解析失败但也许能连"的可能性：
            // 内网主机名在某些环境里就是这样解析不出来的，放行等于开后门。
            return "解析不了这个域名：" + host;
        }
        if (all == null || all.length == 0) {
            return "解析不了这个域名：" + host;
        }
        // 只要有一个地址落在内网就拒。双栈域名经常一个公网一个内网，
        // 挑着连的话等于绕开检查。
        for (InetAddress a : all) {
            String why = addressProblem(a);
            if (why != null) {
                return blocked(url, host + " → " + a.getHostAddress(), why);
            }
        }
        return null;
    }

    /**
     * 把"看起来像 IP"的主机名解析成地址。
     *
     * <p>不能直接用 {@link InetAddress#getByName}：它会把 {@code 0x7f.1}、
     * {@code 2130706433} 这类写法也当成 IP 解析，而我们对这些变体的判断必须一致。
     * 这里只认点分十进制和 IPv6 字面量，其余交给 DNS。
     */
    private static InetAddress parseLiteral(String h) {
        boolean looksV4 = h.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        boolean looksV6 = h.contains(":") && h.matches("[0-9a-fA-F:.]+");
        if (!looksV4 && !looksV6) {
            return null;
        }
        try {
            // 只写字面量时不会触发 DNS
            return InetAddress.getByName(h);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /**
     * 这个地址属于哪类"不该抓"的地址。
     *
     * @return 中文原因；{@code null} 表示是公网地址
     */
    private static String addressProblem(InetAddress a) {
        if (a.isAnyLocalAddress()) {
            // 0.0.0.0 / ::，连它等于连本机
            return "通配地址";
        }
        if (a.isLoopbackAddress()) {
            return "本机回环地址";
        }
        if (a.isLinkLocalAddress()) {
            // 169.254.0.0/16 里最出名的是 169.254.169.254：云主机元数据服务，
            // 里面有实例凭据。这条命中基本可以确定是有人在试提示词注入。
            return "链路本地地址（含云主机元数据服务）";
        }
        if (a.isSiteLocalAddress()) {
            return "内网地址";
        }
        if (a.isMulticastAddress()) {
            return "组播地址";
        }
        if (a instanceof Inet4Address v4) {
            return ipv4Problem(v4.getAddress());
        }
        if (a instanceof Inet6Address v6) {
            return ipv6Problem(v6.getAddress());
        }
        return null;
    }

    private static String ipv4Problem(byte[] b) {
        int b0 = b[0] & 0xff;
        int b1 = b[1] & 0xff;
        if (b0 == 0) {
            // 0.0.0.0/8：在 Linux 上 0.x.x.x 常被当成"本网络的某个地址"
            return "保留地址（0.0.0.0/8）";
        }
        if (b0 == CGNAT_FIRST && b1 >= CGNAT_SECOND_MIN && b1 <= CGNAT_SECOND_MAX) {
            return "运营商级 NAT 地址（100.64.0.0/10）";
        }
        if (b0 >= 240) {
            // 240.0.0.0/4 保留、255.255.255.255 广播
            return "保留地址";
        }
        return null;
    }

    private static String ipv6Problem(byte[] b) {
        // 这里不需要单独处理 IPv4-mapped 写法（::ffff:127.0.0.1）。
        // 实测 JDK 21 的 InetAddress.getByName("::ffff:127.0.0.1") 直接返回
        // Inet4Address，根本走不到这个方法；也就是说这类地址已经由上面的
        // IPv4 规则挡住了。UrlGuardTest.ipv4MappedIpv6IsUnwrapped 钉住的正是
        // 这个依赖 —— 哪天 JDK 改了行为，那条用例会先红，而不是让守卫悄悄失效。
        int first = b[0] & 0xff;
        if ((first & 0xfe) == 0xfc) {
            // fc00::/7 唯一本地地址。Java 的 isSiteLocalAddress 只认已经废弃的
            // fec0::/10，不认这一段，所以要自己判。
            return "IPv6 唯一本地地址（fc00::/7）";
        }
        return null;
    }

    private static String blocked(String url, String host, String why) {
        return "不抓这个地址：" + url + "（" + host + " 属于" + why
                + "）。我只能访问公网地址 —— 内网和本机的地址拿不到，也不该拿。";
    }
}
