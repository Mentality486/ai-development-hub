package com.aihub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ACP 权限请求的审批策略。
 *
 * <p><b>为什么必须有这一层</b>：实测三个 Agent 的权限行为完全不同——
 * OpenCode 从不发 {@code session/request_permission}，自己就把文件改了；
 * Codex 改文件前一定会先问（{@code toolCall.kind="edit"} + 完整 diff + options）；
 * Claude 介于两者之间。如果把权限请求一律回 {@code cancelled}，
 * Codex 会永远卡在"我想改但没人批"，任务表面成功、实际零改动。
 *
 * <p><b>判据只用路径，不用 Agent 的自我声明</b>：早前实测过 Agent 能把文件写到工作目录之外，
 * 而它上报的 {@code locations} 只写了 cwd——所以这里对每个能拿到的路径逐个校验，
 * 只要有一个越界就整体拒绝，绝不采信"我只改了这一个文件"这种说法。
 *
 * <p>分级依据是需求"模块七 默认允许/默认禁止"：
 * <ul>
 *   <li>默认允许：读代码、改任务工作区、构建、测试、看 diff</li>
 *   <li>默认禁止：自动 push、合并主分支、部署生产、改生产库、删重要文件、未授权危险命令</li>
 * </ul>
 * 因此工作区内编辑直接放行（这是设计上允许的），危险命令一律拒绝并留痕，
 * 等第七阶段接入审批中心后再改成"挂起等人批"。
 */
@Component
public class PermissionPolicy {

    private static final Logger log = LoggerFactory.getLogger(PermissionPolicy.class);

    /** 明确拒绝的动作。命中即拒，不做任何猜测性放行。 */
    private static final List<String> DANGEROUS_COMMANDS = List.of(
            "git push", "git merge", "git reset --hard", "git clean -xfd",
            "mvn deploy", "mvn release", "npm publish", "pnpm publish",
            "docker ", "docker-compose", "systemctl", "service ",
            "sudo ", "su -", "chmod 777", "chown root",
            "rm -rf /", "rm -rf ~", "rm -rf .", "mkfs", "dd if=",
            "shutdown", "reboot", "killall", "pkill -9",
            "mysql ", "mysqldump", "redis-cli flushall", "redis-cli flushdb",
            "curl -x post", "ssh ", "scp ", "rsync "
    );

    /**
     * 审批结论。
     *
     * @param allowed 是否放行
     * @param reason  给用户看的一句话原因（会写进执行日志）
     * @param risky   是否属于"本该人工批准"的高危动作（用于前端告警着色）
     */
    public record Decision(boolean allowed, String reason, boolean risky) {
        public static Decision allow(String reason) {
            return new Decision(true, reason, false);
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason, false);
        }

        public static Decision denyRisky(String reason) {
            return new Decision(false, reason, true);
        }
    }

    /**
     * 判定 {@code session/request_permission}。
     *
     * @param params 请求参数，形如 {@code {sessionId, toolCall:{kind,title,locations,content,rawInput}, options:[]}}
     * @param root   本次执行的工作目录（越界判据）
     */
    public Decision decide(JsonNode params, String root) {
        JsonNode toolCall = params.path("toolCall");
        String kind = toolCall.path("kind").asText("").toLowerCase(Locale.ROOT);
        String title = toolCall.path("title").asText("");

        // 1) 先做路径校验：只要有一个路径越界就整体拒绝
        List<String> paths = collectPaths(toolCall);
        for (String p : paths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            if (!within(root, p)) {
                return Decision.denyRisky("拒绝：目标路径在工作目录之外 " + p);
            }
        }

        // 2) 工作区内的读与改，按需求属于默认允许范围
        switch (kind) {
            case "read" -> {
                return Decision.allow("工作区内读取");
            }
            case "edit", "write", "create", "delete", "move" -> {
                // delete/move 风险高于普通编辑，收紧到必须明确有路径信息才放行
                if (("delete".equals(kind) || "move".equals(kind)) && paths.isEmpty()) {
                    return Decision.denyRisky("拒绝：删除/移动未提供可校验的路径");
                }
                return Decision.allow("工作区内编辑");
            }
            case "execute", "shell", "command", "terminal" -> {
                return decideCommand(toolCall, title);
            }
            case "fetch", "think", "search" -> {
                return Decision.allow("非写入类动作: " + kind);
            }
            default -> {
                // 未知 kind 不冒险：早期这里一律 cancelled，导致 Codex 卡死；
                // 现在改为"路径已校验在工作区内就放行"，因为路径校验才是真正的安全边界。
                if (!paths.isEmpty()) {
                    return Decision.allow("工作区内未知动作(" + kind + ")，路径已校验");
                }
                return Decision.denyRisky("拒绝：未知动作类型 " + (kind.isBlank() ? "(空)" : kind)
                        + " 且无可校验路径");
            }
        }
    }

    /** 命令类动作：匹配危险模式则拒绝，否则放行（构建、测试、grep 等属默认允许）。 */
    private Decision decideCommand(JsonNode toolCall, String title) {
        String command = extractCommand(toolCall);
        String haystack = (command.isBlank() ? title : command).toLowerCase(Locale.ROOT);
        for (String bad : DANGEROUS_COMMANDS) {
            if (haystack.contains(bad)) {
                return Decision.denyRisky("拒绝危险命令（命中规则 \"" + bad + "\"）：" + truncate(haystack, 160));
            }
        }
        return Decision.allow("工作区内命令（未命中危险规则）");
    }

    private String extractCommand(JsonNode toolCall) {
        JsonNode raw = toolCall.path("rawInput");
        for (String field : new String[]{"command", "cmd", "shell", "script"}) {
            String v = raw.path(field).asText("");
            if (!v.isBlank()) {
                return v;
            }
        }
        // 有些实现把命令放进数组
        JsonNode arr = raw.path("command");
        if (arr.isArray() && arr.size() > 0) {
            StringBuilder sb = new StringBuilder();
            arr.forEach(n -> sb.append(n.asText("")).append(' '));
            return sb.toString();
        }
        return "";
    }

    /** 汇总一切能拿到的路径：locations[] 与 content[].path 与 rawInput.filePath。 */
    private List<String> collectPaths(JsonNode toolCall) {
        List<String> out = new ArrayList<>();
        JsonNode locations = toolCall.path("locations");
        if (locations.isArray()) {
            locations.forEach(n -> out.add(n.path("path").asText("")));
        }
        JsonNode content = toolCall.path("content");
        if (content.isArray()) {
            content.forEach(n -> out.add(n.path("path").asText("")));
        }
        JsonNode raw = toolCall.path("rawInput");
        String fp = raw.path("filePath").asText("");
        if (!fp.isBlank()) {
            out.add(fp);
        }
        // Codex 会把改动清单放在 rawInput.changes 的 key 上
        raw.path("changes").fieldNames().forEachRemaining(out::add);
        return out.stream().filter(s -> s != null && !s.isBlank()).toList();
    }

    /**
     * 路径是否在工作目录之内。
     *
     * <p>先做字符串规范化比较，再尝试 realPath 消解软链——但不能因为 realPath 失败就放行：
     * 拿不到真实路径时按字符串判定结果执行（失败即视为越界）。
     */
    public boolean within(String root, String path) {
        if (root == null || root.isBlank() || path == null || path.isBlank()) {
            return false;
        }
        try {
            Path r = Path.of(root).toAbsolutePath().normalize();
            Path p = Path.of(path).toAbsolutePath().normalize();
            Path realRoot = resolveReal(r);
            Path realPath = resolveReal(p);
            return realPath.startsWith(realRoot);
        } catch (Exception e) {
            return false;
        }
    }

    /** 尽量取真实路径；文件还不存在时退化为其父目录的真实路径 + 文件名。 */
    private Path resolveReal(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            Path parent = p.getParent();
            if (parent != null) {
                try {
                    return parent.toRealPath().resolve(p.getFileName().toString());
                } catch (IOException ignored) {
                    // 继续退化
                }
            }
            return p;
        }
    }

    /**
     * 从 Agent 给的 options 里挑一个符合意图的 optionId。
     *
     * <p>不能写死 {@code "approved"}：那是 Codex 的命名，Claude 的适配器用
     * {@code allow_once} / {@code allow_always} 之类。按 kind 匹配才是跨实现的正确做法。
     */
    public String pickOptionId(JsonNode options, boolean allow) {
        if (options == null || !options.isArray() || options.isEmpty()) {
            return null;
        }
        List<String> want = allow
                ? List.of("allow_once", "allow_always", "allow")
                : List.of("reject_once", "reject_always", "deny", "abort");
        for (String kind : want) {
            for (JsonNode o : options) {
                if (kind.equalsIgnoreCase(o.path("kind").asText(""))) {
                    String id = o.path("optionId").asText("");
                    if (!id.isBlank()) {
                        return id;
                    }
                }
            }
        }
        // 没有语义匹配时：允许就取第一个，拒绝则不选（交给调用方回 cancelled，
        // 让 Agent 停下来而不是"选了某个选项继续跑"）
        if (allow) {
            String id = options.get(0).path("optionId").asText("");
            return id.isBlank() ? null : id;
        }
        return null;
    }

    private String truncate(String s, int n) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').trim();
        return one.length() <= n ? one : one.substring(0, n) + "…";
    }

    /** 判定结果落日志：审批是安全边界，必须留痕。 */
    public void auditLog(String root, String kind, Decision d) {
        if (d.risky()) {
            log.warn("权限拒绝 [{}] root={} → {}", kind, root, d.reason());
        } else if (d.allowed()) {
            log.debug("权限放行 [{}] root={} → {}", kind, root, d.reason());
        } else {
            log.info("权限拒绝 [{}] root={} → {}", kind, root, d.reason());
        }
    }
}
