package com.aihub.agent.acp;

import com.aihub.common.HubPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * 极简 ACP (Agent Client Protocol) 客户端。
 *
 * <p>为什么自己写：Maven Central 上不存在官方 Java ACP SDK（已实测检索 agent-client-protocol /
 * acp-java / agentclientprotocol 全部 numFound:0），因此只依赖稳定的协议层：
 * stdio + 换行分隔的 JSON-RPC 2.0，方法集 initialize / authenticate / session/new /
 * session/prompt / session/cancel，通知 session/update。
 *
 * <p>该客户端只负责一件事：把一条消息交给 Agent 并把它的输出流式读回来。
 * 不做重试、不做队列、不做业务判断——那些属于任务层。
 */
public class AcpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AcpClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String command;
    /**
     * 真正交给 bash 执行的那条命令。
     *
     * <p>与 {@link #command} 分开是因为两者经常不同：{@code command} 是
     * {@code opencode acp} 这种给人看的原命令，而这一条可能是被沙箱包过的一大串
     * bwrap 参数。日志里必须打前者，否则排查时满屏都是 bind 挂载看不出在跑什么。
     */
    private final String effectiveCommand;
    private final Map<String, String> extraEnv;
    private final long requestTimeoutMs;

    private Process process;
    private OutputStream stdin;
    private BufferedReader stdout;
    private volatile boolean closed;

    private final AtomicLong idSeq = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final ExecutorService readerThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "acp-reader");
        t.setDaemon(true);
        return t;
    });

    /** session/update 通知回调：(sessionId, update 节点) */
    private volatile BiConsumer<String, JsonNode> updateListener;
    /** Agent 反向请求（如 session/request_permission）回调，返回结果节点或 null 表示不支持 */
    private volatile BiConsumer<JsonNode, JsonNode> requestListener;

    public AcpClient(String command, Map<String, String> extraEnv, long requestTimeoutMs) {
        this(command, command, extraEnv, requestTimeoutMs);
    }

    /**
     * @param command          原命令，仅用于日志与报错信息
     * @param effectiveCommand 实际交给 {@code bash -lc} 的命令，可能已被沙箱包装
     */
    public AcpClient(String command, String effectiveCommand,
                     Map<String, String> extraEnv, long requestTimeoutMs) {
        this.command = command;
        this.effectiveCommand = effectiveCommand == null || effectiveCommand.isBlank()
                ? command : effectiveCommand;
        this.extraEnv = extraEnv == null ? Map.of() : extraEnv;
        this.requestTimeoutMs = requestTimeoutMs;
    }

    public void onUpdate(BiConsumer<String, JsonNode> listener) {
        this.updateListener = listener;
    }

    public void onRequest(BiConsumer<JsonNode, JsonNode> listener) {
        this.requestListener = listener;
    }

    /**
     * 拉子进程并开始读 stdin/stdout。
     *
     * <p>命令里允许出现沙箱包装（bwrap …），但 {@code /bin/bash} 本身仍是 Hub 直接起的，
     * 所以 PATH 与 extraEnv 照常生效 —— 沙箱只限制子进程能看到什么。
     */
    public synchronized void start() throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-lc", effectiveCommand);
        pb.environment().put("PATH", HubPaths.withNpmGlobalBin(System.getenv().getOrDefault("PATH", "")));
        pb.environment().putAll(extraEnv);
        pb.redirectErrorStream(false);
        process = pb.start();
        stdin = process.getOutputStream();
        stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        // stderr 单独消费，否则缓冲写满会阻塞 Agent
        final Process p = process;
        Thread errDrain = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    log.debug("[acp stderr] {}", line);
                }
            } catch (IOException ignored) {
                // 进程结束时正常抛出，忽略
            }
        }, "acp-stderr");
        errDrain.setDaemon(true);
        errDrain.start();

        readerThread.submit(this::readLoop);
        log.info("ACP 子进程已启动: {} (pid={})", command, process.pid());
    }

    private void readLoop() {
        try {
            String line;
            while ((line = stdout.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    dispatch(MAPPER.readTree(line));
                } catch (Exception e) {
                    log.debug("ACP 输出无法解析为 JSON，忽略: {}", line);
                }
            }
        } catch (IOException e) {
            if (!closed) {
                log.warn("ACP 读循环结束: {}", e.getMessage());
            }
        } finally {
            // 进程退出，唤醒所有等待中的请求，避免调用方永久阻塞
            pending.forEach((id, f) -> f.completeExceptionally(new IOException("ACP 连接已关闭")));
            pending.clear();
        }
    }

    private void dispatch(JsonNode node) {
        if (node.has("id") && (node.has("result") || node.has("error"))) {
            long id = node.get("id").asLong();
            CompletableFuture<JsonNode> f = pending.remove(id);
            if (f != null) {
                if (node.has("error")) {
                    f.completeExceptionally(new AcpException(node.get("error").toString()));
                } else {
                    f.complete(node.get("result"));
                }
            }
            return;
        }
        // 服务端发来的请求（含 id 且带 method）：反向调用
        if (node.has("id") && node.has("method")) {
            BiConsumer<JsonNode, JsonNode> listener = requestListener;
            try {
                if (listener != null) {
                    listener.accept(node, node.get("id"));
                } else {
                    replyError(node.get("id"), -32601, "method not supported: " + node.get("method").asText());
                }
            } catch (Exception e) {
                replyError(node.get("id"), -32603, e.getMessage());
            }
            return;
        }
        // 通知：session/update
        if (node.has("method")) {
            if ("session/update".equals(node.get("method").asText())) {
                JsonNode params = node.path("params");
                BiConsumer<String, JsonNode> l = updateListener;
                if (l != null) {
                    l.accept(params.path("sessionId").asText(null), params.path("update"));
                }
            }
            return;
        }
        log.debug("ACP 收到未知消息: {}", node);
    }

    /** 发送单向通知（无 id、不等待响应）。session/cancel 这类方法必须用它。 */
    public void notify(String method, JsonNode params) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("method", method);
        req.set("params", params == null ? MAPPER.createObjectNode() : params);
        writeLine(req);
    }

    /**
     * 回写反向请求的结果。
     * 必须在 requestListener 内调用：dispatch() 只负责把请求交给监听器，
     * 不给监听器回写通道的话，Agent 的发问会永远悬着（它会一直等到自己超时）。
     */
    public void reply(JsonNode id, JsonNode result) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.set("id", id);
        req.set("result", result == null ? MAPPER.createObjectNode() : result);
        writeLine(req);
    }

    public void replyError(JsonNode id, int code, String message) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.set("id", id);
        ObjectNode err = req.putObject("error");
        err.put("code", code);
        err.put("message", message == null ? "error" : message);
        writeLine(req);
    }

    private void writeLine(JsonNode node) {
        try {
            synchronized (this) {
                if (stdin == null) {
                    throw new IOException("ACP stdin 未就绪");
                }
                stdin.write((node.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
        } catch (IOException e) {
            throw new AcpException("写入 ACP 失败: " + e.getMessage());
        }
    }

    /** 发送请求并等待响应。超时抛 AcpException。 */
    public JsonNode request(String method, JsonNode params) {
        return request(method, params, requestTimeoutMs);
    }

    public JsonNode request(String method, JsonNode params, long timeoutMs) {
        long id = idSeq.getAndIncrement();
        CompletableFuture<JsonNode> f = new CompletableFuture<>();
        pending.put(id, f);
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.set("params", params == null ? MAPPER.createObjectNode() : params);
        writeLine(req);
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.remove(id);
            throw new AcpException("ACP 请求超时(" + timeoutMs + "ms): " + method);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof AcpException ae ? ae : new AcpException(method + " 失败: " + cause.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AcpException("ACP 请求被中断: " + method);
        }
    }

    /** initialize 握手。返回 agentCapabilities / agentInfo / authMethods。 */
    public JsonNode initialize() {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("protocolVersion", 1);
        ObjectNode caps = params.putObject("clientCapabilities");
        ObjectNode fs = caps.putObject("fs");
        fs.put("readTextFile", true);
        fs.put("writeTextFile", true);
        return request("initialize", params);
    }

    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    public Long pid() {
        return process == null ? null : process.pid();
    }

    /**
     * 关闭子进程。
     *
     * <p><b>必须连同后代进程一起杀</b>：我们启动的是 {@code /bin/bash -lc "opencode acp"}，
     * 真正的 Agent 是 bash 的<b>子进程</b>。只 {@code destroy()} bash 的话，node 进程会被 init
     * 领养后继续跑 —— 实测积累过 68 个残留 {@code codex-acp}，每个几十 MB，最后把内存吃光。
     * 已建立的后代在 bash 死后无父可依，也无法再被我们管理，只能趁现在一并收掉。
     */
    @Override
    public void close() {
        closed = true;
        try {
            if (process != null && process.isAlive()) {
                // 先抓快照再动手：bash 一死，descendants() 就查不到了
                List<ProcessHandle> kids = process.descendants().toList();
                process.destroy();
                for (ProcessHandle kid : kids) {
                    kid.destroy();
                }
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
                for (ProcessHandle kid : kids) {
                    if (kid.isAlive()) {
                        kid.destroyForcibly();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
                process.descendants().forEach(ProcessHandle::destroyForcibly);
            }
        } finally {
            readerThread.shutdownNow();
        }
    }

    /** ACP 调用异常。 */
    public static class AcpException extends RuntimeException {
        public AcpException(String message) {
            super(message);
        }
    }
}
