package com.aihub.agent.discovery;

import com.aihub.agent.acp.AcpClient;
import com.aihub.common.HubPaths;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 单个 Agent 的探测逻辑。
 *
 * <p>三级递进，任何一级失败都停在对应状态，绝不因为"文件在"就认为"能用"：
 * <ol>
 *   <li>L1 文件级：WSL 绝对路径存在且可执行 → 否则 NOT_INSTALLED</li>
 *   <li>L2 运行级：能在本环境跑起来并取到版本号 → 否则 ERROR
 *       （实测踩过：PATH 里的 claude 指向 Windows shim，文件在、能取版本、一跑就 Exec format error）</li>
 *   <li>L3 协议级：ACP initialize 握手成功 → 否则 INSTALLED；握手成功但未认证 → UNAUTHENTICATED；
 *       握手成功且认证可用 → CONNECTABLE</li>
 * </ol>
 */
@Component
public class AgentProbe {

    private static final Logger log = LoggerFactory.getLogger(AgentProbe.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 模型中转。探测必须和中转用同一套环境变量，否则会出现
     * "探测说未认证、实际执行却能跑" 的不一致（这个问题在接入中转前真实发生过）。
     */
    private final com.aihub.agent.runtime.AgentModelRelay modelRelay;

    public AgentProbe(com.aihub.agent.runtime.AgentModelRelay modelRelay) {
        this.modelRelay = modelRelay;
    }

    /** 探测结果。status 已按九状态归一。 */
    public record ProbeResult(
            String status,
            String version,
            String authStatus,
            String authMethod,
            String model,
            String acpVersion,
            String error,
            List<String> checks
    ) {
    }

    public ProbeResult probe(AgentRegistry agent) {
        List<String> checks = new ArrayList<>();

        // ---------- L1 文件级 ----------
        String exe = agent.getExecutablePath();
        if (exe == null || exe.isBlank()) {
            checks.add("L1 可执行文件路径未配置");
            return new ProbeResult(AgentStatus.NOT_INSTALLED, null, "UNKNOWN", null, null, null,
                    "未配置可执行文件路径", checks);
        }
        Path exePath = Paths.get(exe);
        if (!Files.exists(exePath)) {
            checks.add("L1 可执行文件不存在: " + exe);
            return new ProbeResult(AgentStatus.NOT_INSTALLED, null, "UNKNOWN", null, null, null,
                    "可执行文件不存在: " + exe, checks);
        }
        if (!Files.isExecutable(exePath)) {
            checks.add("L1 文件存在但不可执行（权限位缺失）: " + exe);
            return new ProbeResult(AgentStatus.ERROR, null, "UNKNOWN", null, null, null,
                    "文件不可执行: " + exe, checks);
        }
        String realPath;
        try {
            realPath = Files.readSymbolicLink(exePath).toString();
        } catch (Exception e) {
            realPath = exe;
        }
        checks.add("L1 可执行文件存在: " + exe + (realPath.equals(exe) ? "" : " → " + realPath));

        // ---------- L2 运行级：取版本 ----------
        String version = null;
        String runError = null;
        try {
            String out = runCommand(exe + " --version", 20000);
            version = extractVersion(out);
            if (version == null) {
                runError = "命令有输出但无法解析版本号: " + truncate(out, 200);
            } else {
                checks.add("L2 可在本环境运行，版本 " + version);
            }
        } catch (Exception e) {
            runError = e.getMessage();
            checks.add("L2 无法在本环境运行: " + runError);
            // 典型：Exec format error —— 说明指向了别平台的二进制
            return new ProbeResult(AgentStatus.ERROR, null, "UNKNOWN", null, null, null,
                    "可执行文件存在但无法运行: " + runError, checks);
        }
        if (runError != null) {
            return new ProbeResult(AgentStatus.ERROR, null, "UNKNOWN", null, null, null, runError, checks);
        }

        // ---------- L2.5 认证探测（只走官方安全入口，不读凭据文件） ----------
        // 中转模式开启时，官方认证状态不再是判据 —— 我们根本不走官方端点。
        // 但仍然查一次并记录，便于排查"中转没生效时到底缺什么"。
        com.aihub.agent.runtime.AgentModelRelay.Applied relay =
                modelRelay.prepare(agent.getAgentKey(), agent.getModelOverride());
        AuthInfo auth;
        if (relay.relayed()) {
            auth = new AuthInfo("RELAYED", "deepseek", "已切到 DeepSeek 中转，无需官方登录，模型 " + relay.model());
            checks.add("L2.5 模型来源: DeepSeek 中转（" + relay.model() + "），不依赖官方账号认证");
        } else {
            auth = probeAuth(agent);
            checks.add("L2.5 认证状态: " + auth.status + (auth.method == null ? "" : " (" + auth.method + ")")
                    + (auth.detail == null ? "" : " — " + auth.detail));
        }

        // ---------- L3 协议级：ACP 握手 ----------
        String acpVersion = null;
        String acpModel = null;
        String acpError = null;
        String cmd = resolveAcpCommand(agent);
        if (cmd == null) {
            checks.add("L3 无 ACP 启动命令（也无可用的适配器）");
            return new ProbeResult(AgentStatus.INSTALLED, version, auth.status, auth.method, null, null,
                    "缺少 ACP 适配器，无法建立协议会话", checks);
        }
        try (AcpClient client = new AcpClient(cmd, relay.env(), 30000)) {
            client.start();
            // 探测阶段的权限请求一律拒绝：健康检查不该触发任何真实写入或命令执行。
            client.onRequest((req, id) -> {
                var reply = MAPPER.createObjectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", id);
                var outcome = reply.putObject("result").putObject("outcome");
                outcome.put("outcome", "cancelled");
            });
            JsonNode init = client.initialize();
            acpVersion = init.path("agentInfo").path("version").asText(null);
            // 注意：这里曾经误把 authMethods[0].name 当成模型名，结果库里出现 "Login with ChatGPT"
            // 这种认证提示语。认证方式与模型是两回事，模型只能从 session/new 的 configOptions 里取。
            checks.add("L3 ACP 握手成功，protocolVersion=" + init.path("protocolVersion").asInt()
                    + "，agentInfo=" + init.path("agentInfo").path("name").asText("?")
                    + " " + (acpVersion == null ? "" : acpVersion));

            // 探一次真实会话：能建会话才算真正能干活的
            // 实测教训：Claude 的 ACP 会严格校验 cwd 是否存在，目录不存在直接 -32602 拒绝；
            // Codex 未认证时报 -32000 Authentication required；OpenCode 无凭据但自带免费模型可正常建会话。
            ensureDir(agent.getWorkDir());
            SessionAttempt attempt = tryCreateSession(client, agent.getWorkDir(), checks);
            if (attempt.model() != null) {
                acpModel = attempt.model();
            }
            String status;
            if (!attempt.ok()) {
                // 连会话都建不起来
                status = attempt.authRequired() ? AgentStatus.UNAUTHENTICATED : AgentStatus.INSTALLED;
            } else {
                // 关键：session/new 成功不代表能干活。实测 Claude 在完全未登录时 session/new
                // 也会返回 sessionId，但一发 session/prompt 立刻 -32000 Authentication required。
                // 官方认证状态也不能作为判据：OpenCode 报 0 credentials，却能用自带免费模型
                // 正常产出结果。唯一可信的信号是真发一条 prompt 看有没有回答。
                PromptAttempt pa = tryPrompt(client, attempt.sessionId(), checks);
                if (pa.ok()) {
                    status = AgentStatus.ONLINE;
                } else if (pa.authRequired()) {
                    status = AgentStatus.UNAUTHENTICATED;
                } else {
                    status = AgentStatus.ERROR;
                    return new ProbeResult(status, version, auth.status, auth.method, acpModel, acpVersion,
                            "会话可建立但无法执行任务: " + pa.error(), checks);
                }
            }
            return new ProbeResult(status, version, auth.status, auth.method, acpModel, acpVersion, null, checks);
        } catch (Exception e) {
            acpError = e.getMessage();
            checks.add("L3 ACP 握手失败: " + acpError);
            return new ProbeResult(AgentStatus.INSTALLED, version, auth.status, auth.method, null, null,
                    "ACP 握手失败: " + acpError, checks);
        }
    }

    /**
     * 会话创建尝试结果。区分"认证不足"和"目录问题"，因为两者的处置方式完全不同。
     * model 来自 session/new 返回的 configOptions 中 category=model 的 currentValue ——
     * 这是 ACP 里唯一可信的模型来源（实测 OpenCode 会带 11 个可选模型与默认值）。
     */
    private record SessionAttempt(boolean ok, boolean authRequired, boolean cwdProblem, String sessionId,
                                  String model) {
    }

    private SessionAttempt tryCreateSession(AcpClient client, String workDir, List<String> checks) {
        String cwd = workDir == null || workDir.isBlank() ? "/tmp" : workDir;
        try {
            var params = MAPPER.createObjectNode();
            params.put("cwd", cwd);
            params.putArray("mcpServers");
            JsonNode res = client.request("session/new", params, 45000);
            String sid = res.path("sessionId").asText(null);
            if (sid == null) {
                checks.add("L3 会话创建返回但无 sessionId");
                return new SessionAttempt(false, false, false, null, null);
            }
            String model = extractModel(res.path("configOptions"));
            checks.add("L3 能建立会话: " + sid + (model == null ? "" : "，模型 " + model));
            return new SessionAttempt(true, false, false, sid, model);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            boolean authRequired = msg.contains("Authentication required");
            boolean cwdProblem = msg.contains("cwd") && msg.contains("does not exist");
            if (cwdProblem) {
                checks.add("L3 会话创建失败：工作目录不存在 " + cwd + "（已尝试自动创建）");
            } else if (authRequired) {
                checks.add("L3 会话创建失败：需要先完成认证");
            } else {
                checks.add("L3 会话创建失败: " + msg);
            }
            return new SessionAttempt(false, authRequired, cwdProblem, null, null);
        }
    }

    /** 从 configOptions 中取当前模型：只认 category=model 的那一项，取 currentValue。 */
    private String extractModel(JsonNode configOptions) {
        if (configOptions == null || !configOptions.isArray()) {
            return null;
        }
        for (JsonNode opt : configOptions) {
            if ("model".equals(opt.path("category").asText())) {
                String cur = opt.path("currentValue").asText(null);
                if (cur != null && !cur.isBlank()) {
                    return cur;
                }
            }
        }
        return null;
    }

    /** 真实可用性验证：发一条极短 prompt，确认 Agent 真的能产出回答。 */
    private record PromptAttempt(boolean ok, String error) {
        boolean authRequired() {
            return error != null && error.contains("Authentication required");
        }
    }

    private PromptAttempt tryPrompt(AcpClient client, String sessionId, List<String> checks) {
        try {
            var params = MAPPER.createObjectNode();
            params.put("sessionId", sessionId);
            var promptArr = params.putArray("prompt");
            var block = promptArr.addObject();
            block.put("type", "text");
            block.put("text", "Reply with exactly one word: PONG");
            JsonNode res = client.request("session/prompt", params, 90000);
            String stopReason = res.path("stopReason").asText("");
            checks.add("L3 真实 prompt 执行成功（stopReason=" + stopReason + "）");
            return new PromptAttempt(true, null);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            checks.add("L3 真实 prompt 执行失败: " + msg);
            return new PromptAttempt(false, msg);
        } finally {
            var closeParams = MAPPER.createObjectNode();
            closeParams.put("sessionId", sessionId);
            try {
                client.request("session/close", closeParams, 5000);
            } catch (Exception ignored) {
                // 部分实现没有 close，忽略
            }
        }
    }

    /** 确保工作目录存在。ACP 对 cwd 是严格校验的，不存在就拒绝建会话。 */
    private boolean ensureDir(String dir) {
        if (dir == null || dir.isBlank()) {
            return false;
        }
        try {
            Path p = Paths.get(dir);
            if (Files.isDirectory(p)) {
                return true;
            }
            Files.createDirectories(p);
            log.info("已自动创建工作目录: {}", dir);
            return true;
        } catch (Exception e) {
            log.warn("创建工作目录失败: {} ({})", dir, e.getMessage());
            return false;
        }
    }

    /** 解析 ACP 启动命令：优先用配置，其次按 Agent 类型推断。 */
    private String resolveAcpCommand(AgentRegistry agent) {
        if (agent.getAcpCommand() != null && !agent.getAcpCommand().isBlank()) {
            return agent.getAcpCommand();
        }
        if (agent.getAcpAdapterPath() != null && !agent.getAcpAdapterPath().isBlank()
                && Files.isExecutable(Paths.get(agent.getAcpAdapterPath()))) {
            return agent.getAcpAdapterPath();
        }
        return null;
    }

    private record AuthInfo(String status, String method, String detail) {
    }

    /**
     * 认证探测。只用各 CLI 官方的状态查询子命令，绝不读凭据文件、绝不打印 token。
     * 实测可用入口：claude auth status --json / codex login status / opencode auth list
     */
    private AuthInfo probeAuth(AgentRegistry agent) {
        String key = agent.getAgentKey();
        String exe = agent.getExecutablePath();
        try {
            switch (key) {
                case "claude-code" -> {
                    String out = runCommand(exe + " auth status --json", 20000);
                    JsonNode n = MAPPER.readTree(out.trim());
                    boolean loggedIn = n.path("loggedIn").asBoolean(false);
                    String method = n.path("authMethod").asText("none");
                    return new AuthInfo(loggedIn ? "AUTHENTICATED" : "UNAUTHENTICATED", method, null);
                }
                case "codex" -> {
                    String out = runCommand(exe + " login status", 20000);
                    boolean ok = out.toLowerCase().contains("logged in") && !out.toLowerCase().contains("not logged in");
                    return new AuthInfo(ok ? "AUTHENTICATED" : "UNAUTHENTICATED", ok ? "chatgpt" : null, null);
                }
                case "opencode" -> {
                    String out = runCommand(exe + " auth list", 20000);
                    // "0 credentials" 表示无凭据；但 OpenCode 自带免费模型，仍可执行任务
                    boolean none = out.contains("0 credentials");
                    return new AuthInfo(none ? "UNAUTHENTICATED" : "AUTHENTICATED",
                            none ? null : "opencode-login",
                            none ? "无本地凭据，但自带免费模型仍可执行" : null);
                }
                default -> {
                    return new AuthInfo("UNKNOWN", null, "该 Agent 类型无官方认证查询入口");
                }
            }
        } catch (Exception e) {
            return new AuthInfo("UNKNOWN", null, "认证查询失败: " + truncate(e.getMessage(), 120));
        }
    }

    private String runCommand(String command, long timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-lc", command);
        pb.environment().put("PATH", HubPaths.withNpmGlobalBin(System.getenv().getOrDefault("PATH", "")));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() > 64_000) {
                    break;
                }
            }
        }
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("命令超时(" + timeoutMs + "ms)");
        }
        return sb.toString();
    }

    private String extractVersion(String out) {
        if (out == null) {
            return null;
        }
        var m = java.util.regex.Pattern.compile("(\\d+\\.\\d+\\.\\d+(?:[-.][0-9A-Za-z.]+)?)").matcher(out);
        return m.find() ? m.group(1) : null;
    }

    private String truncate(String s, int n) {
        if (s == null) {
            return null;
        }
        String one = s.replace('\n', ' ').trim();
        return one.length() <= n ? one : one.substring(0, n) + "…";
    }
}
