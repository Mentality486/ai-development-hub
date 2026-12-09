package com.aihub.system.llm;

import com.aihub.system.entity.LlmProvider;
import com.aihub.system.mapper.LlmProviderMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 总指挥（小明）的大模型客户端，走 OpenAI 兼容的 {@code /chat/completions}。
 *
 * <p>为什么自己写而不用 Spring AI / LangChain4j：
 * <ul>
 *   <li>只用到一个接口（chat completions），引入框架带来的是一整套自动配置和
 *       版本耦合，出问题时排查成本远大于收益。</li>
 *   <li>用的是 JDK 自带的 {@link HttpClient}，零新增依赖。实测 DeepSeek 的非流式
 *       与流式接口都能正常工作（见 docs/第五阶段验收报告.md 的取证记录）。</li>
 * </ul>
 *
 * <p>两个实测细节（都会让实现看起来"多余"，但去掉就错）：
 * <ol>
 *   <li><b>流式响应里内容在 {@code delta.content}，而推理模型会先吐
 *       {@code delta.reasoning_content}</b>。只读 content 会看到很长一段空输出。</li>
 *   <li><b>HTTP 非 200 时 body 仍是 JSON</b>，必须把错误信息捞出来给用户看，
 *       不能只报"调用失败"，否则用户不知道是 key 错了还是模型名错了。</li>
 * </ol>
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final LlmProperties props;
    private final ObjectMapper objectMapper;
    private final LlmProviderMapper providerMapper;

    public LlmClient(LlmProperties props, ObjectMapper objectMapper, LlmProviderMapper providerMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.providerMapper = providerMapper;
    }

    /**
     * 一条对话消息。role 取 system / user / assistant。
     *
     * <p>用普通类而不是 record：图片是可选的第三个维度，而 record 的
     * 规范化构造器会把"有没有图"变成必填参数，把所有只传文本的调用点都搞脏。
     *
     * <p><b>为什么图片要单独存</b>：OpenAI 协议里带图的消息 {@code content}
     * 不是字符串，而是一个数组：
     * <pre>
     * [{"type":"text","text":"..."},
     *  {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,..."}}]
     * </pre>
     * 之前这里只有纯文本，导致微信发来的图只能变成 {@code "[图片]"} 三个字 ——
     * 模型根本看不到图，却又要它回答图中的内容。
     */
    public static final class Msg {
        private final String role;
        private final String content;
        private final List<String> images;
        /** 助手这一轮发起的工具调用；为空表示这是普通消息。 */
        private final List<ToolCall> toolCalls;
        /** 工具结果消息回填的调用 id（role=tool 时必填，否则上游 400）。 */
        private final String toolCallId;

        public Msg(String role, String content) {
            this(role, content, List.of(), List.of(), null);
        }

        public Msg(String role, String content, List<String> images) {
            this(role, content, images, List.of(), null);
        }

        public Msg(String role, String content, List<String> images,
                   List<ToolCall> toolCalls, String toolCallId) {
            this.role = role;
            this.content = content;
            this.images = images == null ? List.of() : List.copyOf(images);
            this.toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            this.toolCallId = toolCallId;
        }

        public static Msg system(String c) { return new Msg("system", c); }
        public static Msg user(String c) { return new Msg("user", c); }
        public static Msg assistant(String c) { return new Msg("assistant", c); }

        /** 带图片的用户消息。{@code dataUrls} 的每项形如 {@code data:image/jpeg;base64,...}。 */
        public static Msg userWithImages(String c, List<String> dataUrls) {
            return new Msg("user", c, dataUrls);
        }

        /**
         * 助手发起了工具调用的那一轮。
         *
         * <p><b>必须原样带回给上游</b>：工具调用是多轮协议 —— 第二轮的 messages 里
         * 要有一条 assistant(tool_calls=[...]) 跟着若干条 tool(tool_call_id=...)，
         * 少任何一条上游都会 400「messages with role 'tool' must be a response to
         * a preceding message with 'tool_calls'」。
         */
        public static Msg assistantToolCalls(String c, List<ToolCall> calls) {
            return new Msg("assistant", c, List.of(), calls, null);
        }

        /** 工具结果。{@code id} 是那条 assistant 消息里的 {@code ToolCall.id}。 */
        public static Msg toolResult(String id, String c) {
            return new Msg("tool", c, List.of(), List.of(), id);
        }

        public String role() { return role; }
        public String content() { return content; }
        public List<String> images() { return images; }
        public List<ToolCall> toolCalls() { return toolCalls; }
        public String toolCallId() { return toolCallId; }
        public boolean hasImages() { return !images.isEmpty(); }
        public boolean hasToolCalls() { return !toolCalls.isEmpty(); }
    }

    /** 模型发起的一次工具调用。{@code arguments} 是上游给的 JSON 字符串原文。 */
    public record ToolCall(String id, String name, String arguments) {}

    /**
     * 可调用的工具声明（发给上游的 {@code tools} 数组）。
     *
     * <p>{@code parameters} 直接是 JSON Schema 的字符串形式：不同参数结构差别很大，
     * 用固定字段描述反而绕，让实现方自己写一段 schema 更直接。
     */
    public record ToolSpec(String name, String description, String parametersJson) {}

    /**
     * 调用结果。即使成功也带回 usage，便于在页面上看 token 花在哪。
     *
     * <p>{@code promptTokens} 就是这次请求的<b>上下文长度</b>：系统提示词 + 历史 + 当前这句
     * 一起算出来的。想知道"这段对话现在占了多少上下文"，看这个数字即可 ——
     * 自己数字数永远和供应商实际算的对不上（中文按 1~2 token、代码按别的比例）。
     *
     * <p>{@code cachedTokens} 是命中提示缓存的那部分输入，它虽然仍算在 promptTokens 里，
     * 但计费只有零头。把它单列出来，用户才能看出"为什么这次贵/便宜"。
     */
    public record Result(String content, String provider, String model,
                         int promptTokens, int completionTokens, int cachedTokens, long durationMs) {

        /** 总数按"输入+输出"，和供应商 usage.total_tokens 的定义一致。 */
        public int totalTokens() {
            return promptTokens + completionTokens;
        }
    }

    /** 调用失败。带上底层原文，前端能直接看出是 key 错、模型名错还是网络不通。 */
    public static class LlmException extends RuntimeException {
        public LlmException(String message) { super(message); }
        public LlmException(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * 内部标记：这次失败<b>值得再试一次</b>（连接被重置、连不上、超时、上游 429/5xx）。
     * 只在 {@link #withRetry} 的重试循环里流转；重试耗尽才翻成 {@link LlmException}，
     * 带上「已重试 N 次」的完整上下文。实测 magpie 中转 oneshot 场景近三天 14% 的失败
     * 全是连接建立即断（4-7ms），重试能把它们全部救回来。
     */
    private static class TransientUpstream extends RuntimeException {
        TransientUpstream(String message) { super(message); }
        TransientUpstream(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * 重试退避：第一次等 1.5s，第二次等 3s，共 3 次尝试。
     * 不用越来越长的指数退避：用户在聊天框另一头等着，救得回来比省 token 重要，
     * 但也不能让人干等半分钟。测试里会把内容清零，让重试路径不必真等 4.5 秒。
     */
    static final long[] RETRY_DELAYS_MS = {1500, 3000};

    /** 解析后的调用目标：地址、模型、密钥都从"供应商配置 + 身份设置"拼出来。 */
    private record Target(String baseUrl, String apiKey, String model) {}

    /**
     * 按身份上配置的 provider 与 model 解析调用目标。
     *
     * <p>密钥只从环境变量读。库里查不到 provider 就回落到 application.yml 的兜底配置，
     * 这样"数据库还没初始化"时系统仍然能对话，不会直接瘫掉。
     *
     * <p><b>但"回落"必须只发生在没配 provider 的时候</b>。曾经的行为是：配了一个库里不存在的
     * provider（例如手工把 identity 的 llm_provider 改成 {@code magpie} 却没在
     * {@code hub_llm_provider} 里登记），也照样回落 —— 于是地址用了兜底的 DeepSeek、
     * 模型名却还是 {@code group/never-stuck}，请求被上游以
     * {@code The supported API model names are deepseek-flash, deepseek-v4-pro, but you passed group/never-stuck}
     * 拒掉。用户看到的是"400 参数错误"，实际是配置缺一行，这种错位最难排查。
     * 所以现在：显式指定了 provider 却查不到，直接报错并说清怎么修。
     */
    private Target resolve(String providerKey, String model) {
        LlmProvider p = null;
        String wanted = providerKey == null ? "" : providerKey.trim();
        if (!wanted.isEmpty()) {
            try {
                p = providerMapper.selectByKey(wanted);
            } catch (RuntimeException e) {
                log.warn("读取供应商配置失败，回落到默认配置：{}", e.getMessage());
            }
            if (p == null) {
                throw new LlmException("供应商 " + wanted + " 没有在 hub_llm_provider 里登记，"
                        + "无法确定接口地址与密钥变量。请到「跟你的 AI 说话 → 管理接入点」里新增该供应商，"
                        + "或把当前身份切回已登记的供应商。");
            }
        }
        String baseUrl = p != null ? p.getBaseUrl() : props.getBaseUrl();
        String envName = p != null ? p.getApiKeyEnv() : props.getApiKeyEnv();
        String prefix = p != null ? p.getModelPrefix() : null;

        // 密钥来源：页面填的（加密入库）优先，环境变量兜底。
        // 顺序写反会让"页面上填了却不生效"成为静默故障 —— 而这正是本次改动的起因。
        String key;
        if (p != null) {
            ProviderKeys.KeyInfo info = ProviderKeys.resolve(p);
            if (!info.present()) {
                throw new LlmException(ProviderKeys.missingMessage(p));
            }
            key = info.key();
        } else {
            // 只跑 application.yml 兜底配置时没有供应商行，只能读环境变量
            key = envName == null ? null : System.getenv(envName);
            if (key == null || key.isBlank()) {
                throw new LlmException("环境变量 " + envName + " 为空，无法调用大模型。"
                        + "请确认 deploy/.env 里有该变量，并且是用 deploy/start.sh 启动的（start.sh 会把它注入进程）。");
            }
        }

        String m = (model == null || model.isBlank()) ? props.getModel() : model.trim();
        if (prefix != null && !prefix.isBlank() && !m.startsWith(prefix + "/")) {
            m = prefix + "/" + m;
        }
        return new Target(baseUrl, key, m);
    }

    private HttpClient httpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(props.getConnectTimeoutSeconds()))
                // 固定用 HTTP/1.1：实测部分 OpenAI 兼容网关对 h2c 升级支持不完整，
                // 协商失败时表现为"连接超时"，很难排查。对话接口不值得为 h2 冒险。
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private String url(Target t) {
        String b = t.baseUrl().trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return b + "/chat/completions";
    }

    /**
     * 重试壳。{@code attempt} 里抛 {@link TransientUpstream} 表示"值得再试"
     * （连接层抖动、上游 429/5xx），其他异常原样穿出 —— 4xx 参数错重试也是白烧，
     * 中断更不能吞。重试耗尽翻成 {@link LlmException}，把最后一次的原因带上。
     */
    private <T> T withRetry(String what, java.util.function.Supplier<T> attempt) {
        TransientUpstream last = null;
        for (int i = 0; ; i++) {
            try {
                return attempt.get();
            } catch (TransientUpstream e) {
                last = e;
                if (i >= RETRY_DELAYS_MS.length) {
                    break;
                }
                log.warn("{} 第 {} 次尝试失败，{}ms 后重试：{}", what, i + 1, RETRY_DELAYS_MS[i], e.getMessage());
                try {
                    Thread.sleep(RETRY_DELAYS_MS[i]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new LlmException(what + "的重试等待被中断", ie);
                }
            }
        }
        throw new LlmException(what + "失败（已重试 " + RETRY_DELAYS_MS.length
                + " 次，仍然不成功）：最后原因是 " + last.getMessage(), last);
    }

    /**
     * 发一次请求。传输层异常（连不上/被重置/超时）统一翻成可重试的
     * {@link TransientUpstream} —— 中转（magpie 这类）最常见的死法就是连接
     * 建立即断，实测 4-7ms 就返回错误，重试几乎必然换到一条好连接。
     */
    private <T> HttpResponse<T> sendOnce(Target t, String payload,
                                         Map<String, String> extraHeaders,
                                         HttpResponse.BodyHandler<T> handler) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(t)))
                .timeout(Duration.ofSeconds(props.getTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + t.apiKey());
        if (extraHeaders != null) {
            extraHeaders.forEach(b::header);
        }
        HttpRequest req = b.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build();
        try {
            return httpClient().send(req, handler);
        } catch (java.io.IOException e) {
            throw new TransientUpstream(reason(e, url(t)), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("大模型调用被中断", e);
        }
    }

    /** 状态检查（响应正文是字符串的版本）。429/5xx 标记可重试；其余非 2xx 直接失败。 */
    private static void requireOk(String what, int code, String body) {
        if (code == 429 || code / 100 == 5) {
            throw new TransientUpstream("上游返回 " + code + "：" + abbreviate(body));
        }
        if (code / 100 != 2) {
            // 把上游原文带出来。实测 400 的原文形如
            // {"error":{"message":"The supported API model names are deepseek-flash, ..."}}
            // 直接透出比"调用失败"有用一百倍。
            throw new LlmException(what + "返回 " + code + "：" + abbreviate(body));
        }
    }

    /** 状态检查（流式版本）：错误正文要先从 InputStream 读成文字。 */
    private static void requireOk(String what, int code, java.io.InputStream body) {
        if (code / 100 == 2) {
            return;
        }
        String text;
        try {
            text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            // 错误详情读不出来也按可重试处理：反正这次请求没产出任何东西
            throw new TransientUpstream("上游返回 " + code + "（错误详情读取失败：" + e + "）", e);
        }
        requireOk(what, code, text);
    }

    /**
     * 把异常翻成一句能指路的话。
     *
     * <p>为什么需要它：{@code java.net.ConnectException} 的 {@code getMessage()}
     * 返回 <b>null</b> —— 异常对象本身不带 message，细节在后者的 cause 里。
     * 修复前这里是 {@code e.getMessage()}，于是"网关没起"这种最常见、
     * 最容易修的故障，在所有地方（日志、hub_llm_usage.error、用户看到的回复）
     * 都呈现为「大模型工具轮调用失败（7ms）：null」。看到 null 的人只会怀疑
     * 代码有 bug，不会想到去 `ss -ltnp | grep 3425`。
     *
     * <p>所以这里至少要说清"连不上哪儿"。上游地址是要给的：它是配置项，
     * 不是密钥，而运维第一件要做的事正是核对它。
     */
    private static String reason(Throwable e, String url) {
        String msg = e.getMessage();
        if (e instanceof java.net.http.HttpConnectTimeoutException) {
            return "连接 " + url + " 超时（对端没响应）";
        }
        if (e instanceof java.net.ConnectException) {
            return "连不上 " + url + "（对端没有在监听，或端口不对）";
        }
        if (e instanceof java.net.UnknownHostException) {
            return "域名解析失败：" + (msg == null ? url : msg);
        }
        if (e instanceof java.net.http.HttpTimeoutException) {
            return "请求 " + url + " 超时（对端已连接但迟迟不返回）";
        }
        if (msg != null && !msg.isBlank()) {
            // 有些包装异常的 message 只有类名，那样等于没说
            String cls = e.getClass().getSimpleName();
            return msg.equals(cls) ? cls + "（无详细信息）" : msg;
        }
        // 没有 message 也没有已知类型：至少给出类名，别只给 null
        return e.getClass().getSimpleName() + "（无详细信息，见服务端日志的堆栈）";
    }

    private ObjectNode buildBody(Target t, List<Msg> messages, boolean stream, Integer maxTokens, Double temperature) {
        return buildBody(t, messages, stream, maxTokens, temperature, null);
    }

    /**
     * 拼请求体。{@code tools} 非空时带上工具声明，并强制 {@code tool_choice=auto}。
     *
     * <p>工具声明为空就必须<b>完全不带</b> {@code tools} 字段，而不是传一个空数组：
     * 部分网关（含 magpie）对空数组会直接 400。
     */
    private ObjectNode buildBody(Target t, List<Msg> messages, boolean stream, Integer maxTokens,
                                 Double temperature, List<ToolSpec> tools) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", t.model());
        ArrayNode arr = body.putArray("messages");
        for (Msg m : messages) {
            ObjectNode n = arr.addObject();
            n.put("role", m.role());
            // 工具结果消息：content 是纯字符串，另带 tool_call_id。
            // 这一条不能走下面的 images 分支，否则上游不认。
            if (m.toolCallId() != null) {
                n.put("content", m.content() == null ? "" : m.content());
                n.put("tool_call_id", m.toolCallId());
                continue;
            }
            if (m.hasImages()) {
                // 带图时必须用 content 数组。混着传字符串会被上游 400 拒掉。
                ArrayNode parts = n.putArray("content");
                ObjectNode textPart = parts.addObject();
                textPart.put("type", "text");
                textPart.put("text", m.content() == null ? "" : m.content());
                for (String url : m.images()) {
                    ObjectNode imgPart = parts.addObject();
                    imgPart.put("type", "image_url");
                    imgPart.putObject("image_url").put("url", url);
                }
            } else {
                n.put("content", m.content() == null ? "" : m.content());
            }
            // 助手那一轮的 tool_calls 必须原样带回，否则下一轮的 tool 消息没有归属。
            if (m.hasToolCalls()) {
                ArrayNode calls = n.putArray("tool_calls");
                for (ToolCall c : m.toolCalls()) {
                    ObjectNode cn = calls.addObject();
                    cn.put("id", c.id());
                    cn.put("type", "function");
                    ObjectNode fn = cn.putObject("function");
                    fn.put("name", c.name());
                    fn.put("arguments", c.arguments() == null ? "{}" : c.arguments());
                }
            }
        }
        body.put("stream", stream);
        if (stream) {
            // 不带这一项，流式响应里根本没有任何 usage，等于"用了多少"永远是个谜。
            // 实测 magpie 与 DeepSeek 都支持：会在最后一个 chunk 里附一个 usage 对象。
            body.putObject("stream_options").put("include_usage", true);
        }
        body.put("max_tokens", maxTokens == null ? props.getMaxTokens() : maxTokens);
        if (temperature != null) {
            body.put("temperature", temperature);
        }
        if (tools != null && !tools.isEmpty()) {
            ArrayNode ta = body.putArray("tools");
            for (ToolSpec s : tools) {
                ObjectNode tn = ta.addObject();
                tn.put("type", "function");
                ObjectNode fn = tn.putObject("function");
                fn.put("name", s.name());
                fn.put("description", s.description());
                if (s.parametersJson() != null && !s.parametersJson().isBlank()) {
                    try {
                        fn.set("parameters", objectMapper.readTree(s.parametersJson()));
                    } catch (Exception e) {
                        // 参数 schema 写坏了不能让整段对话失败 —— 退化成无参工具
                        fn.putObject("parameters").put("type", "object");
                    }
                } else {
                    fn.putObject("parameters").put("type", "object");
                }
            }
            body.put("tool_choice", "auto");
        }
        return body;
    }

    /**
     * 非流式调用。适合"要完整结果再处理"的场景（意图识别、任务拆解的 JSON 输出）。
     */
    public Result chat(String providerKey, String model, List<Msg> messages, Integer maxTokens, Double temperature) {
        if (!props.isEnabled()) {
            throw new LlmException("大模型接入已关闭（hub.llm.enabled=false）");
        }
        Target t = resolve(providerKey, model);
        long start = System.currentTimeMillis();
        try {
            ObjectNode body = buildBody(t, messages, false, maxTokens, temperature);
            String payload = objectMapper.writeValueAsString(body);

            HttpResponse<String> resp = withRetry("大模型调用", () -> {
                HttpResponse<String> r = sendOnce(t, payload, null,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                requireOk("大模型调用", r.statusCode(), r.body());
                return r;
            });
            long cost = System.currentTimeMillis() - start;

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode choice = root.path("choices").path(0);
            String content = choice.path("message").path("content").asText("");
            String reasoning = choice.path("message").path("reasoning_content").asText("");
            if (content.isBlank() && props.isExposeReasoning() && !reasoning.isBlank()) {
                content = reasoning;
            }
            JsonNode usage = root.path("usage");
            int pt = usage.path("prompt_tokens").asInt(0);
            int ct = usage.path("completion_tokens").asInt(0);
            int cached = readCached(usage);
            String usedModel = root.path("model").asText(t.model());
            log.debug("LLM 调用完成 model={} 耗时={}ms tokens={}/{}", usedModel, cost, pt, ct);
            return new Result(content, providerKey, usedModel, pt, ct, cached, cost);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("大模型调用失败（" + (System.currentTimeMillis() - start) + "ms）：" + reason(e, url(t)), e);
        }
    }

    /**
     * 带工具的一轮调用（非流式）。
     *
     * <p><b>为什么这一轮不用流式</b>：工具调用要先拿到完整的 {@code tool_calls}
     * 才能执行 —— 流式下 arguments 是分片拼起来的，边收边执行等于拿半截 JSON 去跑。
     * 所以工具轮走非流式，只有<b>拿到工具结果后的最终回答</b>才走流式推给用户。
     * 代价是用户要多等一次完整往返，换来的是"能真的查到东西"。
     */
    public Turn chatTools(String providerKey, String model, List<Msg> messages,
                          List<ToolSpec> tools, Integer maxTokens, Double temperature) {
        if (!props.isEnabled()) {
            throw new LlmException("大模型接入已关闭（hub.llm.enabled=false）");
        }
        Target t = resolve(providerKey, model);
        long start = System.currentTimeMillis();
        try {
            ObjectNode body = buildBody(t, messages, false, maxTokens, temperature, tools);
            String payload = objectMapper.writeValueAsString(body);

            HttpResponse<String> resp = withRetry("大模型工具轮调用", () -> {
                HttpResponse<String> r = sendOnce(t, payload, null,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                requireOk("大模型工具轮调用", r.statusCode(), r.body());
                return r;
            });
            long cost = System.currentTimeMillis() - start;

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode msg = root.path("choices").path(0).path("message");
            String content = msg.path("content").asText("");
            List<ToolCall> calls = new ArrayList<>();
            JsonNode tc = msg.path("tool_calls");
            if (tc.isArray()) {
                int i = 0;
                for (JsonNode n : tc) {
                    String id = n.path("id").asText("");
                    if (id.isBlank()) {
                        // 少数网关不带 id。上游要求下一轮 tool 消息必须有 id，
                        // 这里补一个可复现的，不能留空。
                        id = "call_" + start + "_" + i;
                    }
                    calls.add(new ToolCall(id,
                            n.path("function").path("name").asText(""),
                            n.path("function").path("arguments").asText("{}")));
                    i++;
                }
            }
            JsonNode usage = root.path("usage");
            String usedModel = root.path("model").asText(t.model());
            Result r = new Result(content, providerKey, usedModel,
                    usage.path("prompt_tokens").asInt(0),
                    usage.path("completion_tokens").asInt(0),
                    readCached(usage), cost);
            return new Turn(r, calls);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("大模型工具轮调用失败（" + (System.currentTimeMillis() - start) + "ms）：" + reason(e, url(t)), e);
        }
    }

    /** 一轮工具调用的结果：模型说的话 + 它想调用的工具（可能为空）。 */
    public record Turn(Result result, List<ToolCall> toolCalls) {
        public boolean wantsTools() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    /** 非流式的简写：单轮用户输入。 */
    public Result chat(String providerKey, String model, String systemPrompt, String userPrompt) {
        List<Msg> msgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            msgs.add(Msg.system(systemPrompt));
        }
        msgs.add(Msg.user(userPrompt));
        return chat(providerKey, model, msgs, null, null);
    }

    /**
     * 流式调用。每个增量文本片段回调给 {@code onDelta}。
     *
     * <p>只读 {@code delta.content}，丢弃 {@code reasoning_content} —— 推理过程对用户没有价值，
     * 而且混在正文里会让回答读起来像自言自语。需要排障时把 hub.llm.expose-reasoning 打开。
     *
     * <p><b>返回 Result 而不是 String</b>：流式同样要能回答"这段对话占了多少上下文"。
     * 靠 {@code stream_options.include_usage} 让上游在最后补一个只含 usage 的 chunk，
     * 这里把它攒进结果里。上游不认这个参数时 usage 就是 0，前端不画占比即可，
     * 不影响对话本身 —— 统计数据缺失绝不能让正在进行的对话失败。
     */
    public Result chatStream(String providerKey, String model, List<Msg> messages,
                             Integer maxTokens, Double temperature, Consumer<String> onDelta) {
        return chatStreamTools(providerKey, model, messages, null, maxTokens, temperature, onDelta)
                .result();
    }

    /**
     * 带工具的流式调用。
     *
     * <p><b>关键取舍：正文照常边收边推，工具调用在收流结束后才执行</b>。
     *
     * <p>为什么不把工具调用也做成流式边收边执行：上游把 {@code tool_calls} 的
     * {@code arguments} 分成很多片发（{@code delta.tool_calls[0].function.arguments}
     * 是逐段拼接的），边收边解析等于拿半截 JSON 去跑，必然解析失败。
     * 所以这里的做法是：一边把 {@code delta.content} 推给前端（用户立刻看到字在动），
     * 一边在旁边把 tool_call 的分片拼完整；流结束后如果发现模型要调工具，
     * 就把已经推出去的那点正文收回不算 —— 由调用方决定要不要清屏重来。
     *
     * <p>实际上模型一旦决定调工具，{@code content} 通常就是空的（它先把工具跑完再说人话），
     * 所以"边推边发现要调工具"这种难看的情况很少发生，但必须处理好：
     * 真发生了就以工具轮的结果为准，不让用户看到半句被截断的话。
     */
    public Turn chatStreamTools(String providerKey, String model, List<Msg> messages,
                                List<ToolSpec> tools, Integer maxTokens, Double temperature,
                                Consumer<String> onDelta) {
        if (!props.isEnabled()) {
            throw new LlmException("大模型接入已关闭（hub.llm.enabled=false）");
        }
        Target t = resolve(providerKey, model);
        StringBuilder all = new StringBuilder();
        // 按 index 攒分片：OpenAI 协议里同一个调用的 name 只发一次、arguments 分多次
        Map<Integer, StringBuilder> argBuf = new java.util.LinkedHashMap<>();
        Map<Integer, String> nameBuf = new java.util.LinkedHashMap<>();
        Map<Integer, String> idBuf = new java.util.LinkedHashMap<>();
        long start = System.currentTimeMillis();
        int pt = 0;
        int ct = 0;
        int cached = 0;
        try {
            ObjectNode body = buildBody(t, messages, true, maxTokens, temperature, tools);
            String payload = objectMapper.writeValueAsString(body);

            // 重试只护住「连接建立」这一段：send 一返回，字节就可能已经推给用户了，
            // 流中途断掉没法倒带重放 —— 那种失败照旧往上传，由调用方决定怎么救。
            HttpResponse<java.io.InputStream> resp = withRetry("大模型流式调用", () -> {
                HttpResponse<java.io.InputStream> r = sendOnce(t, payload,
                        Map.of("Accept", "text/event-stream"),
                        HttpResponse.BodyHandlers.ofInputStream());
                requireOk("大模型流式调用", r.statusCode(), r.body());
                return r;
            });

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        // 空行是 SSE 的分隔符，注释行以 ':' 开头，都可以跳过
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) {
                        continue;
                    }
                    JsonNode chunk = objectMapper.readTree(data);
                    JsonNode delta = chunk.path("choices").path(0).path("delta");
                    String piece = delta.path("content").asText("");
                    if (props.isExposeReasoning() && piece.isEmpty()) {
                        piece = delta.path("reasoning_content").asText("");
                    }
                    if (!piece.isEmpty()) {
                        all.append(piece);
                        if (onDelta != null) {
                            onDelta.accept(piece);
                        }
                    }
                    // 工具调用分片：name/id 只发一次，arguments 逐段拼接。
                    // 必须按 index 归并，否则两个并行调用（实测模型经常一次发两个搜索）
                    // 的参数会拼到同一个 buffer 里，变成一个不存在的超长 JSON。
                    JsonNode tc = delta.path("tool_calls");
                    if (tc.isArray()) {
                        for (JsonNode c : tc) {
                            int idx = c.path("index").asInt(0);
                            if (!c.path("id").asText("").isBlank()) {
                                idBuf.put(idx, c.path("id").asText(""));
                            }
                            if (!c.path("function").path("name").asText("").isBlank()) {
                                nameBuf.put(idx, c.path("function").path("name").asText(""));
                            }
                            String argPiece = c.path("function").path("arguments").asText("");
                            if (!argPiece.isEmpty()) {
                                argBuf.computeIfAbsent(idx, k -> new StringBuilder()).append(argPiece);
                            }
                        }
                    }
                    // usage 只在最后一个 chunk 出现（可能和 choices 分开，也可能为空数组）。
                    // 用 max 而不是赋值：万一上游分多次发，取最大不会越算越少。
                    JsonNode u = chunk.path("usage");
                    if (u.isObject()) {
                        pt = Math.max(pt, u.path("prompt_tokens").asInt(0));
                        ct = Math.max(ct, u.path("completion_tokens").asInt(0));
                        cached = Math.max(cached, readCached(u));
                    }
                }
            }
            List<ToolCall> calls = new ArrayList<>();
            for (Map.Entry<Integer, StringBuilder> e : argBuf.entrySet()) {
                String nm = nameBuf.getOrDefault(e.getKey(), "");
                if (nm.isBlank()) {
                    continue;
                }
                String id = idBuf.getOrDefault(e.getKey(), "call_" + start + "_" + e.getKey());
                String args = e.getValue().toString();
                calls.add(new ToolCall(id, nm, args.isBlank() ? "{}" : args));
            }
            Result r = new Result(all.toString(), providerKey, t.model(), pt, ct, cached,
                    System.currentTimeMillis() - start);
            return new Turn(r, calls);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("大模型流式调用失败：" + reason(e, url(t)), e);
        }
    }

    /**
     * 从 usage 里取"命中提示缓存"的 token 数。
     *
     * <p>三种写法都见过，必须都认：OpenAI/DeepSeek 规范是
     * {@code prompt_tokens_details.cached_tokens}；magpie 另外平铺了
     * {@code prompt_cache_hit_tokens} 和 {@code cached_tokens}。
     * 只认一种的结果是"明明缓存命中率很高，页面上却显示 0%"，然后用户
     * 以为缓存没生效去改配置 —— 越改越错。
     */
    private static int readCached(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return 0;
        }
        int cached = usage.path("prompt_tokens_details").path("cached_tokens").asInt(0);
        cached = Math.max(cached, usage.path("prompt_cache_hit_tokens").asInt(0));
        cached = Math.max(cached, usage.path("cached_tokens").asInt(0));
        cached = Math.max(cached, usage.path("cache_read_input_tokens").asInt(0));
        return cached;
    }

    /**
     * 连通性自检：发一条最短的请求，只验证"能不能通"。
     *
     * <p>必须用<b>传入的 model</b>，不能用配置里的默认值 —— 用户在设置页把模型切成
     * v4-pro 之后点"测试"，要验的是 v4-pro 能不能用。实测踩过：用默认值会让自检
     * 永远返回 deepseek-flash，用户以为切换没生效。
     *
     * <p><b>max_tokens 必须给足</b>：deepseek-flash 是推理模型，会先输出
     * {@code reasoning_content} 再输出正文。实测给 16 个 token 时全部被思考过程吃掉，
     * 正文是空字符串 —— 表现为"自检通过但回复为空"，很容易被误判成故障。
     * 这里给 512 并显式要求短回答，两头都留足余量。
     */
    public Result selfTest(String providerKey, String model) {
        return chat(providerKey, model,
                List.of(Msg.system("你只需回答 OK 两个字母，不要任何解释。"),
                        Msg.user("ping")),
                512, 0.0);
    }

    /**
     * 用一组<b>还没入库</b>的配置做一次真实调用，验证地址与密钥是否可用。
     *
     * <p>与 {@link #selfTest} 的区别：那个按身份上已保存的配置测，这个测的是
     * "用户在弹窗里刚填的这一套"。填完 key 想先确认能用再保存，需要的正是后者 ——
     * 否则只能先存、再切过去、发现不通、再改回来，中间会留下一个坏配置。
     *
     * <p>走的是同一条 {@code /chat/completions} 路径而不是只打 {@code /models}：
     * 有的网关允许列模型但拒绝推理（额度耗尽、分组未授权），只测列表会给出虚假的"通过"。
     * 代价是要花一点 token，用 512 上限压在最小。
     */
    public Result testEndpoint(String baseUrl, String apiKey, String model, String modelPrefix) {
        if (!props.isEnabled()) {
            throw new LlmException("大模型接入已关闭（hub.llm.enabled=false）");
        }
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.isEmpty()) {
            throw new LlmException("接口地址不能为空");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new LlmException("还没有可用的 API Key");
        }
        String m = model == null ? "" : model.trim();
        if (m.isEmpty()) {
            throw new LlmException("要先指定一个模型才能测（列表接口只证明地址通，不证明这个模型可用）");
        }
        String prefix = modelPrefix == null ? "" : modelPrefix.trim();
        if (!prefix.isEmpty() && !m.startsWith(prefix + "/")) {
            m = prefix + "/" + m;
        }
        Target t = new Target(base, apiKey.trim(), m);
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> resp = httpClient().send(
                    HttpRequest.newBuilder(URI.create(url(t)))
                            .timeout(Duration.ofSeconds(props.getTimeoutSeconds()))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + t.apiKey())
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    buildBody(t,
                                            List.of(Msg.system("你只需回答 OK 两个字母，不要任何解释。"),
                                                    Msg.user("ping")),
                                            false, 512, 0.0)
                                            .toString(),
                                    StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long ms = System.currentTimeMillis() - start;
            if (resp.statusCode() != 200) {
                throw new LlmException("HTTP " + resp.statusCode() + "：" + abbreviate(resp.body()));
            }
            JsonNode root = objectMapper.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            JsonNode usage = root.path("usage");
            return new Result(content, t.baseUrl(), t.model(),
                    usage.path("prompt_tokens").asInt(0),
                    usage.path("completion_tokens").asInt(0),
                    readCached(usage), ms);
        } catch (LlmException e) {
            throw e;
        } catch (java.net.ConnectException e) {
            throw new LlmException("连不上 " + t.baseUrl() + "。检查接口地址与端口，以及该服务是否在跑。", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmException("请求超时（" + props.getTimeoutSeconds() + " 秒）。地址可能不通。", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("测试被中断", e);
        } catch (Exception e) {
            throw new LlmException("测试失败：" + e.getMessage(), e);
        }
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 500 ? t : t.substring(0, 500) + "…";
    }
}
