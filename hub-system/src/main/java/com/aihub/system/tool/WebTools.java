package com.aihub.system.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 联网工具：搜索、抓网页、查天气。
 *
 * <p><b>为什么自己抓而不接搜索 API</b>：接 Bing/Google 官方 API 要申请 key、
 * 要配置、有免费额度限制。而这里的需求量极小（一个人偶尔问一两句），
 * 抓公开搜索结果页完全够用，且<b>零配置</b> —— 装好就能用，不用先教用户去申请 key。
 * 代价是上游改版会失效，所以解析逻辑写得宽松，抓不到就如实说抓不到。
 *
 * <p><b>实测结论（不是推测）</b>：
 * <ul>
 *   <li>{@code cn.bing.com/search} 能直连（200）。<b>但必须带 {@code Accept-Language: zh-CN}</b> ——
 *       不带时返回的是另一套页面结构，{@code b_algo} 在但 {@code <h2>} 一个都没有，
 *       解析结果恒为空，看起来像"搜不到东西"。</li>
 *   <li>百度搜索页返回 302，抓不了；DuckDuckGo 直连不通（要代理）。</li>
 *   <li>{@code wttr.in} 直连可用，{@code ?format=3} 直接返回一行
 *       "Changzhou: 🌤️ +18°C"。</li>
 * </ul>
 *
 * <p>所有方法<b>永不抛异常</b>：网络失败是常态，模型需要看到"为什么失败"
 * 才能换个查法或如实告诉用户。抛异常会把整轮对话打断，用户一个答案都得不到。
 */
@Component
public class WebTools {

    private static final Logger log = LoggerFactory.getLogger(WebTools.class);

    /** 浏览器 UA。Bing 对默认的 Java UA 会返回精简页或直接拒绝。 */
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    /** 抓回来的正文上限。不设上限时一个大页面能吃掉几万 token，对话直接翻车。 */
    private static final int MAX_TEXT = 6000;

    /** 单次抓取最多读多少字节。防止有人贴一个几百兆的地址上来。 */
    private static final int MAX_BYTES = 2 * 1024 * 1024;

    private final ObjectMapper objectMapper;

    public WebTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * HTTP 客户端。
     *
     * <p>跟着 {@code hub.git.proxy} 走同一个代理配置：那台开发机直连 GitHub 不通、
     * 而 DuckDuckGo 之类也要代理。拆成两个配置会让用户面对"为什么 git 能clone
     * 但搜不到东西"这种解释不清的问题。留空 = 直连。
     */
    private HttpClient http(String proxy) {
        HttpClient.Builder b = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // 刻意不跟随重定向：交给下面的 get() 一跳一跳地跟。
                // Redirect.NORMAL 会自己跟到最终地址，而跳转目标完全不经过
                // UrlGuard —— 一个公网页面 302 到 169.254.169.254 就能绕过
                // 全部检查。这是 SSRF 最经典的绕法，必须堵。
                .followRedirects(HttpClient.Redirect.NEVER);
        if (proxy != null && !proxy.isBlank()) {
            try {
                URI p = URI.create(proxy.trim());
                b.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(
                        p.getHost(), p.getPort() <= 0 ? 80 : p.getPort())));
            } catch (RuntimeException e) {
                log.warn("代理配置无法解析，本次直连：{}（{}）", proxy, e.getMessage());
            }
        }
        return b.build();
    }

    /** 最多跟几跳。跟多了没意义，正常页面一两跳就到。 */
    private static final int MAX_REDIRECTS = 5;

    private String get(String url, String proxy, String acceptLanguage) {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            try {
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(current))
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", UA)
                        .header("Accept",
                                "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                        .GET();
                if (acceptLanguage != null) {
                    rb.header("Accept-Language", acceptLanguage);
                }
                HttpResponse<java.io.InputStream> resp = http(proxy)
                        .send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());

                int code = resp.statusCode();
                if (code >= 300 && code < 400) {
                    String next = nextHop(current, resp.headers().firstValue("location").orElse(null));
                    if (next == null) {
                        log.warn("重定向目标被守卫拦下或无法解析：{} → {}",
                                current, resp.headers().firstValue("location").orElse("(无)"));
                        return null;
                    }
                    current = next;
                    continue;
                }
                if (code / 100 != 2) {
                    return null;
                }
                byte[] buf;
                try (java.io.InputStream in = resp.body()) {
                    buf = in.readNBytes(MAX_BYTES);
                }
                return new String(buf, StandardCharsets.UTF_8);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.debug("抓取失败 {}：{}", current, e.getMessage());
                return null;
            }
        }
        log.debug("重定向次数超过 {}，放弃：{}", MAX_REDIRECTS, url);
        return null;
    }

    /**
     * 解析一次重定向的落点。
     *
     * <p>抽成独立方法是为了能单测：真发一次跨越内网的重定向需要架服务器，
     * 而架在本机的服务器本身就会被守卫挡掉 —— 那个测试根本没法写。
     *
     * @param current  当前地址，用于解析相对路径
     * @param location 响应头里的 Location
     * @return 下一跳的绝对地址；{@code null} 表示不要跟（无 location、解析失败、或目标被守卫拒绝）
     */
    static String nextHop(String current, String location) {
        if (location == null || location.isBlank()) {
            return null;
        }
        String resolved;
        try {
            resolved = URI.create(current).resolve(location.trim()).toString();
        } catch (RuntimeException e) {
            return null;
        }
        // 每一跳都要单独过守卫：第一跳是公网不代表第二跳也是。
        return UrlGuard.check(resolved) == null ? resolved : null;
    }

    // ===================== web_search =====================

    /**
     * 搜索并返回若干条结果。
     *
     * @return 形如 "1. 标题\n   https://...\n   摘要" 的多行文本；失败时返回一句原因
     */
    public String search(String query, String proxy) {
        if (query == null || query.isBlank()) {
            return "搜索词是空的，没法搜。";
        }
        String q = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8);
        // cn.bing.com 且带 Accept-Language 才是可解析的那套结构（见类注释）
        String url = "https://cn.bing.com/search?q=" + q + "&setlang=zh-CN&ensearch=0";
        String html = get(url, proxy, "zh-CN,zh;q=0.9,en;q=0.8");
        if (html == null) {
            return "搜索请求失败（网络不通或被拒绝）。可以试试直接给我一个具体网址，我用 fetch_url 去抓。";
        }
        List<Map<String, String>> items = parseBing(html);
        if (items.isEmpty()) {
            // 搜到页面但解析不出结果：如实说，让模型自己决定是换关键词还是告诉用户
            return "搜索页拿到了，但没有解析出结果（可能被反爬挡了，或者这个词太冷门）。"
                    + "换一个更具体的说法再搜一次，或者直接给我网址。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("搜索「").append(query.trim()).append("」的结果：\n");
        int i = 1;
        for (Map<String, String> it : items) {
            sb.append(i++).append(". ").append(it.get("title")).append('\n');
            if (!it.get("url").isBlank()) {
                sb.append("   ").append(it.get("url")).append('\n');
            }
            if (!it.get("snippet").isBlank()) {
                sb.append("   ").append(it.get("snippet")).append('\n');
            }
        }
        sb.append("\n（以上是搜索结果摘要。要更准确的信息，挑一条用 fetch_url 打开原网页看正文。）");
        return sb.toString();
    }

    /**
     * 从 Bing 结果页抽标题/链接/摘要。
     *
     * <p>用"先切 b_algo 块、块内再找 h2/a/p"的两段式，而不是一条大正则：
     * 一条大正则遇到嵌套标签就会跨块匹配，把第一条的链接配到最后一条的摘要上。
     */
    private List<Map<String, String>> parseBing(String html) {
        List<Map<String, String>> out = new ArrayList<>();
        Matcher m = Pattern.compile("<li class=\"b_algo\".*?(?=<li class=\"b_algo\"|</ol>)",
                Pattern.DOTALL).matcher(html);
        while (m.find() && out.size() < 8) {
            String block = m.group();
            String title = first(block, "<h2[^>]*>(.*?)</h2>");
            String url = attr(block, "<a[^>]+href=\"([^\"]+)\"");
            String snippet = first(block, "<p[^>]*>(.*?)</p>");
            title = strip(title);
            snippet = strip(snippet);
            // Bing 的跳转链接（bing.com/ck/a?...&u=）没法直接抓，但作为引用还能看
            if (title.isBlank() && snippet.isBlank()) {
                continue;
            }
            Map<String, String> it = new LinkedHashMap<>();
            it.put("title", title);
            it.put("url", url);
            it.put("snippet", snippet.length() > 300 ? snippet.substring(0, 300) + "…" : snippet);
            out.add(it);
        }
        return out;
    }

    private static String first(String s, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private static String attr(String s, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(s);
        return m.find() ? m.group(1) : "";
    }

    /** 去标签 + 解实体 + 压空白。 */
    private static String strip(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String t = s.replaceAll("(?is)<script.*?</script>", " ")
                .replaceAll("(?is)<style.*?</style>", " ")
                .replaceAll("<[^>]+>", " ");
        t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&ldquo;", "“").replace("&rdquo;", "”").replace("&mdash;", "—");
        t = t.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\n\\s*\\n+", "\n");
        return t.trim();
    }

    // ===================== fetch_url =====================

    /**
     * 抓一个网页的正文。
     *
     * <p>只做"去标签 + 压空白"这种轻量清洗，不上 Readability：引入第三方解析库
     * 为了偶尔抓一次网页不值当，而且它猜错正文区间时更难解释。
     */
    public String fetch(String url, String proxy) {
        // 先过守卫：这个 URL 是模型给的，而模型的输入来自用户消息和网页正文 ——
        // 一条构造过的提示词可以让它去抓 169.254.169.254 上的云主机元数据，
        // 或者本机 18080 的管理接口，抓回来的内容还会再进上下文回给用户。
        // 修复前这里只有一句 startsWith("http://")，对内网地址完全没有概念。
        String blocked = UrlGuard.check(url);
        if (blocked != null) {
            return blocked;
        }
        String u = url.trim();
        String body = get(u, proxy, "zh-CN,zh;q=0.9,en;q=0.8");
        if (body == null) {
            return "抓不到这个地址（网络不通、404 或被拦）。地址：" + u;
        }
        // 优先取 JSON：很多 API 返回的就是 JSON，去标签会把它毁掉
        String trimmed = body.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return abbreviate(trimmed, MAX_TEXT);
        }
        String text = strip(body);
        if (text.isBlank()) {
            return "页面抓到了，但抽不出正文（可能是纯脚本渲染的前端页面）。地址：" + u;
        }
        return abbreviate(text, MAX_TEXT);
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n…（后面还有 " + (s.length() - max) + " 字，已截断）";
    }

    // ===================== weather =====================

    /**
     * 查天气。用 wttr.in（免 key，直连可用）。
     *
     * <p>不用 open-meteo：实测这台机器 `api.open-meteo.com` **直连不通**（000）。
     *
     * <p><b>为什么一次返回三天而不是只返回当前</b>：实测只返回一行当前天气时，
     * 用户问「明天」模型就会再调一次 fetch_url 自己去抓 wttr.in 的完整页面，
     * 抓回来的是一页 HTML 表格，它还得再解析一遍 —— 一次提问跑了三轮工具。
     * 直接把今天/明天/后天都摆出来，模型看一眼就能回答，不用再兜圈子。
     */
    public String weather(String city, String proxy) {
        if (city == null || city.isBlank()) {
            return "没说要查哪个城市。";
        }
        String c = URLEncoder.encode(city.trim(), StandardCharsets.UTF_8);
        // j1 是结构化 JSON，含三天预报；比解析 HTML 页面稳得多
        String body = get("https://wttr.in/" + c + "?format=j1&lang=zh", proxy, "zh-CN,zh;q=0.9");
        String jsonWeather = body == null ? "" : summarizeJ1(body, city.trim());
        if (jsonWeather.isBlank()) {
            // JSON 解析失败时退回单行格式，总比什么都没有强
            String line = get("https://wttr.in/" + c + "?format=3&lang=zh", proxy, "zh-CN,zh;q=0.9");
            if (line != null) {
                String s = strip(line);
                if (!s.isBlank() && !s.toLowerCase().contains("unknown location")) {
                    return "天气：" + s + "\n（只有当前实况，没取到未来几天。）";
                }
            }
            return "天气服务连不上，或没查到「" + city.trim() + "」（可能城市名不对，试试拼音 Changzhou）。";
        }
        return jsonWeather;
    }

    /**
     * 把 wttr.in 的 {@code format=j1} JSON 压缩成三行。
     *
     * <p>只取"最低/最高温 + 天气描述 + 降水概率"，其余字段（紫外线、风向十六档、
     * 每三小时一条）对一个问天气的人全是噪音，塞进上下文还占 token。
     */
    private String summarizeJ1(String body, String city) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode days = root.path("weather");
            if (!days.isArray() || days.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append(city).append(" 的天气（来源 wttr.in，实时数据）：\n");
            String[] labels = {"今天", "明天", "后天"};
            int n = Math.min(days.size(), 3);
            for (int i = 0; i < n; i++) {
                JsonNode d = days.get(i);
                String date = d.path("date").asText("");
                String min = d.path("mintempC").asText("");
                String max = d.path("maxtempC").asText("");
                // 取当天中午那一段的描述，比 hourly 第一条更能代表"这一天什么样"
                JsonNode hourly = d.path("hourly");
                String desc = "";
                String chance = "";
                if (hourly.isArray() && !hourly.isEmpty()) {
                    JsonNode mid = hourly.get(Math.min(4, hourly.size() - 1));
                    desc = mid.path("lang_zh").path(0).path("value").asText("");
                    if (desc.isBlank()) {
                        desc = mid.path("weatherDesc").path(0).path("value").asText("");
                    }
                    chance = mid.path("chanceofrain").asText("");
                }
                String label = i < labels.length ? labels[i] : date;
                sb.append("- ").append(label);
                if (!date.isBlank()) {
                    sb.append("（").append(date).append("）");
                }
                sb.append("：");
                if (!max.isBlank() || !min.isBlank()) {
                    sb.append(min).append("~").append(max).append("℃");
                }
                if (!desc.isBlank()) {
                    sb.append("，").append(desc);
                }
                if (!chance.isBlank()) {
                    sb.append("，降水概率 ").append(chance).append("%");
                }
                sb.append('\n');
            }
            sb.append("（这是预报，不是实况。要更细的按小时数据，再问一句。）");
            return sb.toString();
        } catch (Exception e) {
            log.debug("天气 JSON 解析失败：{}", e.getMessage());
            return "";
        }
    }

    /** 解析 JSON 参数的通用取字段，工具分发用。 */
    public JsonNode json(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(arguments);
        } catch (Exception e) {
            // 模型偶尔会把参数写成非 JSON（比如直接给一句裸文本）
            ObjectNode n = objectMapper.createObjectNode();
            n.put("_raw", arguments);
            return n;
        }
    }

    /** 宽松取字符串：先看 key，没有就把整个参数当值用（模型直接传裸文本时能兜住）。 */
    public static String str(JsonNode n, String key) {
        if (n == null) {
            return "";
        }
        JsonNode v = n.get(key);
        if (v != null && !v.isNull()) {
            return v.asText("");
        }
        JsonNode raw = n.get("_raw");
        return raw == null ? "" : raw.asText("");
    }
}
