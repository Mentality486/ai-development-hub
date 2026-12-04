package com.aihub.system.llm;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 拉取某个 OpenAI 兼容接入点支持的模型清单（{@code GET {baseUrl}/models}）。
 *
 * <p><b>为什么值得做这个</b>：以前加模型要人肉去翻文档抄模型 ID。抄错一个字符，
 * 报错是上游的 {@code The supported API model names are ...}，用户看到的是"参数错误"。
 * 而 {@code /models} 是 OpenAI 兼容协议里的标配接口，两家实测都能用：
 * <pre>
 * deepseek  {"data":[{"id":"deepseek-flash","name":"DeepSeek-V4.1-Flash","context_window":1048576}, ...]}
 * magpie    {"data":[{"id":"group/never-stuck","display_name":"永不卡住","context_window":1000000}, ...]}
 * </pre>
 *
 * <p><b>所以解析必须宽松</b>：{@code id} 是唯一可以假定存在的字段；显示名有的叫
 * {@code display_name} 有的叫 {@code name}，有的根本没有；上下文长度有
 * {@code context_window} / {@code context_length} / {@code max_input_tokens} 三种写法。
 * 这里按顺序挨个试，取不到就不显示 —— 不能因为一家多写了个字段就让整份清单解析失败。
 *
 * <p><b>顺带的收益</b>：拉清单要带密钥，所以它同时是一次<b>密钥有效性验证</b>。
 * 用户填错 key，在「拉取模型」这一步就会看到 {@code 401}，而不是等到第一次对话才发现。
 * 这也是为什么它要区分「连不上」和「连上了但被拒」——前者是地址填错，后者是 key 错。
 */
@Component
public class ModelCatalog {

    private static final Logger log = LoggerFactory.getLogger(ModelCatalog.class);

    private final ObjectMapper objectMapper;

    public ModelCatalog(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 拉取模型清单。
     *
     * @param baseUrl     接入点根地址，如 {@code https://api.deepseek.com/v1}
     * @param apiKey      明文密钥（从页面表单直接传来，不落库）
     * @param modelPrefix 该接入点要求的前缀，如 {@code deepseek}；为空表示不加
     * @return 模型列表，每项含 {@code modelId / displayName / contextWindow}
     * @throws BusinessException 地址不通、被拒、返回的不是 JSON，都会带可读原因
     */
    public List<Map<String, Object>> discover(String baseUrl, String apiKey, String modelPrefix) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "接口地址不能为空");
        }
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "接口地址必须以 http:// 或 https:// 开头");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "还没有填 API Key，拉不到模型清单");
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }

        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/models"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + apiKey.trim())
                .header("Accept", "application/json")
                .GET();

        HttpResponse<String> resp;
        try {
            resp = httpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.net.ConnectException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "连不上 " + base + "。检查接口地址、端口，以及该服务是否在运行。");
        } catch (java.net.http.HttpTimeoutException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "访问 " + base + "/models 超时（20 秒）。地址可能不通，或对方不在这个网络上。");
        } catch (javax.net.ssl.SSLException e) {
            // 最常见的成因是域名拼错一个字母（api.deepseak.com），对方给的证书
            // 跟这个域名对不上。原文是 "PKIX path building failed"，对用户没有信息量。
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "跟 " + base + " 的 HTTPS 握手没通过（证书域名不匹配）。最常见的原因是接口地址里的域名拼错了。"
                            + "如果你确定地址是对的、且对方用的是自签证书，那需要把它的证书导入 JVM 的信任库。");
        } catch (java.io.IOException e) {
            // SSLHandshakeException 在部分 JDK 上不是直接抛出的，会被包成 IOException，
            // 这里按消息内容再兜一次，避免又露出 PKIX 这种术语。
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("PKIX") || msg.contains("certificate")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "跟 " + base + " 的 HTTPS 证书校验没通过。最常见的原因是接口地址里的域名拼错了。");
            }
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "访问 " + base + "/models 失败：" + msg);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "拉取模型清单被中断");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "访问 " + base + "/models 失败：" + e.getMessage());
        }

        String body = resp.body() == null ? "" : resp.body();
        int code = resp.statusCode();
        if (code == 401 || code == 403) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "密钥被拒绝（HTTP " + code + "）。确认这把 Key 是这家服务的、没过期、且有模型列表权限。"
                            + "对方返回：" + abbreviate(body));
        }
        if (code == 404) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "地址 " + base + "/models 不存在（HTTP 404）。多数 OpenAI 兼容服务是 https://…/v1，"
                            + "少部分是 /v4（如智谱）。请检查接口地址是否写全了版本段。");
        }
        if (code != 200) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "拉取模型清单失败（HTTP " + code + "）：" + abbreviate(body));
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "返回的不是 JSON（这个地址可能不是 OpenAI 兼容接口）：" + abbreviate(body));
        }

        JsonNode arr = root.path("data");
        if (!arr.isArray()) {
            // 少数网关把清单放在 models / result 下，跟着试一下，避免"看着像兼容却拉不到"
            arr = root.path("models");
        }
        if (!arr.isArray()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "返回里没有模型清单（data 不是数组）：" + abbreviate(body));
        }

        String prefix = modelPrefix == null || modelPrefix.isBlank() ? null : modelPrefix.trim();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String id = text(n, "id");
            if (id == null || id.isBlank()) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("modelId", id);
            String name = firstText(n, "display_name", "name", "title");
            m.put("displayName", name == null ? id : name);
            Long ctx = firstLong(n, "context_window", "context_length", "max_input_tokens", "max_context_tokens");
            m.put("contextWindow", ctx);
            if (prefix != null && !id.startsWith(prefix + "/")) {
                // 不是所有网关的 /models 都带前缀，但调用时又要求带 —— 这里提示出来
                m.put("needPrefix", prefix);
            }
            out.add(m);
        }
        if (out.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这个接入点返回了空的模型清单。可能 key 没有列模型的权限，请改用「手动填模型 ID」。");
        }
        out.sort((a, b2) -> String.valueOf(a.get("modelId")).compareToIgnoreCase(String.valueOf(b2.get("modelId"))));
        log.info("接入点 {} 返回 {} 个模型", base, out.size());
        return out;
    }

    private HttpClient httpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // 同 LlmClient：部分网关对 h2c 支持不完整，协商失败会表现成"连接超时"
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String firstText(JsonNode n, String... fields) {
        for (String f : fields) {
            String v = text(n, f);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static Long firstLong(JsonNode n, String... fields) {
        for (String f : fields) {
            JsonNode v = n.get(f);
            if (v != null && v.isNumber()) {
                return v.asLong();
            }
            if (v != null && v.isTextual()) {
                try {
                    return Long.parseLong(v.asText().trim());
                } catch (NumberFormatException ignored) {
                    // 有的网关把数字写成字符串，也有的写成 "128k"，后者只能放弃
                }
            }
        }
        return null;
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }
}
