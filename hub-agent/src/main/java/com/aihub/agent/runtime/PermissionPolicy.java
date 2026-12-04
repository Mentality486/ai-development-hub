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
 *
 * <h2>命令判定为什么不能是"整串子串匹配"</h2>
 *
 * <p>早期实现是 {@code haystack.contains("docker ")} 这种整条命令的子串匹配。
 * 实测代价极其明显：一次审阅任务里 Agent 连着跑了五条 <em>只读</em> 命令——
 * <pre>
 *   find $W/docker -type f            → 命中 "docker "
 *   grep -nE 'image:|build:' .../docker-compose.yml → 命中 "docker-compose"
 *   git show HEAD:docker/docker-compose.yml | sed -n '1,140p' → 命中 "docker-compose"
 * </pre>
 * 五条命令全部被判成"危险命令"，一次执行挂了六张审批单等人点，而它们做的只是
 * 列目录、grep 配置文件、看 git 里的历史版本。人被这种单子淹没之后，
 * 真正的 {@code docker compose down} 反而没人细看了——**噪声会吃掉信号**。
 *
 * <p>所以现在按"这个动作到底要执行什么"判定，而不是"命令里提到了什么词"：
 * <ol>
 *   <li>把命令按 {@code ; && || | 换行} 切成独立段（引号内的分隔符不算）；</li>
 *   <li>每段跳过前置的 {@code VAR=value} 赋值，取第一个 token 的 basename 当"程序名"；</li>
 *   <li>程序名命中危险程序表才拦；{@code git/mvn/npm} 这类再看子命令；</li>
 *   <li>{@code sed -i}、{@code find -delete/-exec} 这种"只读程序 + 危险开关"单独认出来。</li>
 * </ol>
 * 路径 {@code .../docker/docker-compose.yml} 的 basename 是 {@code docker-compose.yml}，
 * 不等于 {@code docker-compose}，因此不会再误伤——这是本次改造的核心收益。
 *
 * <p><b>仍然保留一道保守兜底</b>：遇到 {@code bash -c "..."} 这类"把命令藏在参数里"的写法，
 * 会递归分析引号内的载荷；认不出程序名时退回"危险词按整 token 匹配"，
 * 宁可多问一次，也不因为看不懂就放过去。
 */
@Component
public class PermissionPolicy {

    private static final Logger log = LoggerFactory.getLogger(PermissionPolicy.class);

    /**
     * 程序名 → 它最坏能造成什么（按 basename 精确匹配）。
     *
     * <p>注意这里是<b>程序名</b>，不是"命令里出现的词"。{@code /a/b/docker-compose.yml}
     * 作为参数出现不会命中——这正是修复前误伤五条只读命令的原因。
     *
     * <p><b>为什么从 List 改成带风险档的 Map</b>：原来这张表只有一个含义"危险"，
     * 于是 {@code docker ps}（看一眼容器状态）与 {@code docker compose down}
     * （停掉别人正在用的环境）待遇相同，都要人点头。而人一天要点十几张单之后，
     * 就不再看了。风险档让"要不要批"由级别与本机影响面决定，而不是"是否出现在这张表里"。
     */
    private static final java.util.Map<String, Risk> DANGEROUS_PROGRAMS = java.util.Map.ofEntries(
            // 本地容器与编排：起停本机环境，失败能重来 → 本地基建
            java.util.Map.entry("docker", Risk.LOCAL_INFRA),
            java.util.Map.entry("docker-compose", Risk.LOCAL_INFRA),
            java.util.Map.entry("podman", Risk.LOCAL_INFRA),
            // 集群：改的是共享环境，别人也在用 → 出仓库
            java.util.Map.entry("kubectl", Risk.PUBLISH),
            java.util.Map.entry("helm", Risk.PUBLISH),
            // 服务与账户：动的是这台机器本身
            java.util.Map.entry("systemctl", Risk.LOCAL_INFRA),
            java.util.Map.entry("service", Risk.LOCAL_INFRA),
            java.util.Map.entry("su", Risk.PUBLISH),
            java.util.Map.entry("sudo", Risk.PUBLISH),
            java.util.Map.entry("doas", Risk.PUBLISH),
            java.util.Map.entry("shutdown", Risk.LOCAL_INFRA),
            java.util.Map.entry("reboot", Risk.LOCAL_INFRA),
            java.util.Map.entry("halt", Risk.LOCAL_INFRA),
            java.util.Map.entry("poweroff", Risk.LOCAL_INFRA),
            java.util.Map.entry("killall", Risk.DESTRUCTIVE),
            // 磁盘：不可逆
            java.util.Map.entry("mkfs", Risk.DESTRUCTIVE),
            java.util.Map.entry("fdisk", Risk.DESTRUCTIVE),
            java.util.Map.entry("dd", Risk.DESTRUCTIVE),
            java.util.Map.entry("mount", Risk.LOCAL_INFRA),
            java.util.Map.entry("umount", Risk.LOCAL_INFRA),
            // 跨机器复制与远控：数据出去了就收不回
            java.util.Map.entry("ssh", Risk.PUBLISH),
            java.util.Map.entry("scp", Risk.PUBLISH),
            java.util.Map.entry("sftp", Risk.PUBLISH),
            java.util.Map.entry("rsync", Risk.PUBLISH),
            java.util.Map.entry("nc", Risk.PUBLISH),
            java.util.Map.entry("ncat", Risk.PUBLISH),
            java.util.Map.entry("telnet", Risk.PUBLISH),
            // 数据库：写进去的数据没有"撤销"
            java.util.Map.entry("mysqldump", Risk.NONE),
            java.util.Map.entry("mysql", Risk.PUBLISH),
            java.util.Map.entry("psql", Risk.PUBLISH),
            java.util.Map.entry("mongo", Risk.PUBLISH),
            java.util.Map.entry("mongosh", Risk.PUBLISH),
            // 权限与账户
            java.util.Map.entry("chown", Risk.DESTRUCTIVE),
            java.util.Map.entry("chgrp", Risk.DESTRUCTIVE),
            java.util.Map.entry("useradd", Risk.PUBLISH),
            java.util.Map.entry("userdel", Risk.PUBLISH),
            java.util.Map.entry("usermod", Risk.PUBLISH),
            java.util.Map.entry("passwd", Risk.PUBLISH),
            java.util.Map.entry("visudo", Risk.PUBLISH)
    );

    /**
     * 只读程序：即使参数里出现危险词也放行（参数的语义由程序自己解释）。
     *
     * <p>典型误伤：{@code grep -nE 'docker' docker-compose.yml}、{@code git show HEAD:docker/x.yml}。
     * 这些命令一个字节都改不了，拦下来只会消耗人的注意力。
     */
    private static final List<String> READ_ONLY_PROGRAMS = List.of(
            "cat", "head", "tail", "less", "more", "wc", "ls", "ll", "echo", "printf",
            "grep", "egrep", "fgrep", "rg", "ag", "ack",
            "sort", "uniq", "cut", "tr", "paste", "join", "comm", "column",
            "jq", "yq", "awk", "sed",
            "basename", "dirname", "readlink", "realpath", "stat", "file", "tree",
            "du", "df", "pwd", "which", "whereis", "type", "command",
            "diff", "cmp", "md5sum", "sha1sum", "sha256sum",
            "date", "env", "printenv", "uname", "whoami", "id", "groups",
            "test", "true", "false", "expr", "seq", "sleep",
            "nl", "fold", "expand", "rev", "tac", "split", "od", "hexdump",
            "find", "xargs"
    );

    /** 需要看子命令的程序：{@code git show} 与 {@code git push} 是两回事。 */
    private static final List<String> SHELLS = List.of(
            "bash", "sh", "zsh", "dash", "ksh", "fish", "csh", "tcsh"
    );

    /**
     * 子命令级规则：程序名 → (子命令 → 是否需要再看参数开关)。
     *
     * <p>拆成"程序 + 子命令 + 额外关健词"三层是因为 {@code git push} 危险而
     * {@code git show} 不危险，{@code mvn deploy} 危险而 {@code mvn test} 不危险。
     */
    private static final List<Rule> RULES = List.of(
            new Rule("git", List.of("push", "merge", "rebase", "reset", "clean", "filter-branch"),
                    List.of(), "git 的写历史动作"),
            new Rule("git", List.of("reset"), List.of("--hard"), "git reset --hard"),
            new Rule("git", List.of("clean"), List.of("-xfd", "-fdx", "-fd", "-df"), "git clean -xfd"),
            new Rule("mvn", List.of("deploy", "release"), List.of(), "Maven 发布"),
            new Rule("gradle", List.of("publish"), List.of(), "Gradle 发布"),
            new Rule("npm", List.of("publish", "unpublish", "deprecate"), List.of(), "npm 发布"),
            new Rule("pnpm", List.of("publish", "unpublish"), List.of(), "pnpm 发布"),
            new Rule("yarn", List.of("publish"), List.of(), "yarn 发布"),
            new Rule("pip", List.of("install", "uninstall"), List.of(), "pip 安装"),
            new Rule("pip3", List.of("install", "uninstall"), List.of(), "pip 安装"),
            new Rule("curl", List.of(), List.of("-x post", "--data", "-d @", "--upload-file", "-t "),
                    "curl 的写操作"),
            new Rule("wget", List.of(), List.of("--post-data", "--post-file"), "wget 的写操作"),
            new Rule("redis-cli", List.of("flushall", "flushdb", "shutdown", "config"), List.of(),
                    "redis 的破坏性命令"),
            new Rule("chmod", List.of(), List.of("777", "a+w", "o+w"), "chmod 放开权限"),
            new Rule("pkill", List.of(), List.of("-9", "kill"), "pkill -9"),
            new Rule("kill", List.of(), List.of("-9"), "kill -9"),
            new Rule("rm", List.of(), List.of("-rf", "-fr", "-r -f", "--no-preserve-root"),
                    "递归强删"),
            new Rule("truncate", List.of(), List.of(), "截断文件"),
            new Rule("shred", List.of(), List.of(), "覆写删除文件")
    );

    /** 单条子命令规则。 */
    private record Rule(String program, List<String> subcommands, List<String> flags, String label) {
    }

    /**
     * 只读程序上"会让它变成写操作"的开关，按程序分开列。
     *
     * <p><b>不能混成一张表</b>：{@code sed -i} 是原地改文件，但 {@code grep -i} 只是忽略大小写。
     * 早期版本把 {@code " -i"} 当成全局危险开关，于是
     * {@code grep -hiE '^CREATE TABLE' ...}、{@code ls -la -i} 全被判成写操作 ——
     * 又是一批只读命令变成审批单。
     */
    private static final java.util.Map<String, List<String>> WRITE_MODIFIERS = java.util.Map.of(
            "sed", List.of(" -i", "--in-place"),
            "find", List.of("-delete", "-exec", "-execdir", "-ok"),
            "awk", List.of("system(", "| \"sh", "printf", "print >"),
            "gawk", List.of("system(", "print >"),
            "xargs", List.of("rm ", "sh -c"),
            "sort", List.of(" -o", "--output"),
            "tee", List.of()
    );

    /**
     * 动作的风险档位：决定"要不要人点一下"。
     *
     * <p>分界线只有一条：<b>失败之后能不能靠 git 或重新构建恢复</b>。
     * 能恢复的（改工作区里的文件）不该拦住人；不能恢复的（推了别人的分支、
     * 往生产库写了数据）必须人点头。
     *
     * <p>按档位而不是按"是否命中规则"决定要不要审批 —— 这是本次改造的另一半。
     * 之前的逻辑是"只要命中规则就一律建单"，而规则表里既有 {@code git push}
     * 也有 {@code find -delete}，于是"改了一个工作区内的文件"与"推主分支"
     * 享受同等待遇，人一天要点十几张单，最后闭着眼点同意。
     */
    public enum Risk {
        /** 只读或纯计算，一个字节都不会改。 */
        NONE,
        /** 只改本次执行的工作目录：靠 git diff 能看清、能回滚。 */
        WORKSPACE,
        /** 本地基建：起停容器、装依赖。改的是这台机器而不是代码，失败能重来。 */
        LOCAL_INFRA,
        /** 破坏性：递归删除、截断、改历史、改权限。可能丢掉没提交的东西。 */
        DESTRUCTIVE,
        /** 出仓库：push / merge / deploy / 生产库 / 集群。影响别人且不可逆。 */
        PUBLISH,
        /** 越界：工作目录之外的路径。无审批通道，直接拒。 */
        BOUNDARY
    }

    /**
     * 审批结论。
     *
     * @param allowed 是否放行
     * @param reason  给用户看的一句话原因（会写进执行日志）
     * @param risk    这个动作最坏能造成什么（决定要不要人工审批）
     */
    public record Decision(boolean allowed, String reason, Risk risk) {
        public static Decision allow(String reason) {
            return new Decision(true, reason, Risk.NONE);
        }

        public static Decision allow(String reason, Risk risk) {
            return new Decision(true, reason, risk);
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason, Risk.NONE);
        }

        public static Decision deny(String reason, Risk risk) {
            return new Decision(false, reason, risk);
        }

        public static Decision denyRisky(String reason) {
            return new Decision(false, reason, Risk.DESTRUCTIVE);
        }

        /**
         * 是否属于"本该人工批准"的动作。
         *
         * <p>保留这个便捷判断是因为审计与前端着色都在用它；它现在等价于
         * "除只读与工作区编辑之外都是"。
         */
        public boolean risky() {
            return risk == Risk.BOUNDARY || risk == Risk.DESTRUCTIVE
                    || risk == Risk.PUBLISH || risk == Risk.LOCAL_INFRA;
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
                return Decision.allow("工作区内读取", Risk.NONE);
            }
            case "edit", "write", "create", "move" -> {
                return Decision.allow("工作区内编辑", Risk.WORKSPACE);
            }
            case "delete" -> {
                // 删除在 git 眼里也是"改动"（git 能恢复已提交的部分），
                // 但没提交的新文件一旦删了就没了 —— 归为破坏性，用档位决定谁要批。
                if (paths.isEmpty()) {
                    return Decision.denyRisky("拒绝：删除未提供可校验的路径");
                }
                return Decision.allow("工作区内删除", Risk.DESTRUCTIVE);
            }
            case "execute", "shell", "command", "terminal" -> {
                return decideCommand(toolCall, title);
            }
            case "fetch", "think", "search" -> {
                return Decision.allow("非写入类动作: " + kind, Risk.NONE);
            }
            default -> {
                // 未知 kind 不冒险：早期这里一律 cancelled，导致 Codex 卡死；
                // 现在改为"路径已校验在工作区内就放行"，因为路径校验才是真正的安全边界。
                if (!paths.isEmpty()) {
                    return Decision.allow("工作区内未知动作(" + kind + ")，路径已校验", Risk.WORKSPACE);
                }
                return Decision.denyRisky("拒绝：未知动作类型 " + (kind.isBlank() ? "(空)" : kind)
                        + " 且无可校验路径");
            }
        }
    }

    /**
     * 命令类动作：按"真正要执行什么"判定，而不是命令里出现了什么词。
     *
     * <p>判定顺序：切段 → 逐段认程序名 → 命中规则的按档位归风险 → 没命中的按只读放行。
     */
    private Decision decideCommand(JsonNode toolCall, String title) {
        String command = extractCommand(toolCall);
        String target = command.isBlank() ? title : command;
        Danger hit = analyze(target);
        if (hit != null) {
            return Decision.deny(hitText(hit), hit.risk());
        }
        return Decision.allow("工作区内命令（未命中危险规则）", Risk.NONE);
    }

    /** 命中规则的说明文字，格式被 {@code ApprovalGate} 用来回答"为什么这条要审批"。 */
    static String hitText(Danger hit) {
        return "拒绝危险命令（命中规则 \"" + hit.rule() + "\"）：" + truncate(hit.detail(), 160);
    }

    /** 一条命中的危险规则。{@code risk} 决定它要不要人点一下同意。 */
    private record Danger(String rule, String detail, Risk risk) {
    }

    /** 把一条命令（可能含管道、分号、多个子命令）拆开逐段判定。 */
    private Danger analyze(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        for (String segment : splitSegments(command)) {
            Danger d = analyzeSegment(segment);
            if (d != null) {
                return d;
            }
        }
        return null;
    }

    /** 判一段。返回 null 表示这段是安全的。 */
    private Danger analyzeSegment(String segment) {
        List<String> tokens = tokenize(segment);
        if (tokens.isEmpty()) {
            return null;
        }

        // 跳过前置的 VAR=value 赋值：`W=/path; grep ...` 这一段本身只是赋值
        int i = 0;
        while (i < tokens.size() && isAssignment(tokens.get(i))) {
            i++;
        }
        if (i >= tokens.size()) {
            return null;
        }

        String program = basename(tokens.get(i));
        // 允许 `env FOO=1 cmd` / `nice -n 19 cmd` / `nohup cmd` 这类包装
        while (i + 1 < tokens.size() && WRAPPERS.contains(program)) {
            i++;
            while (i < tokens.size() && (isAssignment(tokens.get(i)) || tokens.get(i).startsWith("-"))) {
                i++;
            }
            if (i >= tokens.size()) {
                return null;
            }
            program = basename(tokens.get(i));
        }
        if (program.isEmpty()) {
            return null;
        }

        List<String> args = tokens.subList(i + 1, tokens.size());
        String lowerProgram = program.toLowerCase(Locale.ROOT);
        String lowerSegment = segment.toLowerCase(Locale.ROOT);

        // a) 危险程序：按 basename 精确匹配
        Risk programRisk = DANGEROUS_PROGRAMS.get(lowerProgram);
        if (programRisk != null) {
            // mysqldump 这类只读的也在表里（它属于"数据库程序"这一族），
            // 但风险档是 NONE —— 分级的意义就在于这种例外有地方待
            return new Danger(lowerProgram, segment.trim(), programRisk);
        }

        // b) 把命令藏在引号里的写法：递归分析载荷
        Danger nested = analyzeNested(lowerProgram, args);
        if (nested != null) {
            return nested;
        }

        // c) 子命令规则（git push / mvn deploy / docker ... 已在上面拦掉）
        for (Rule r : RULES) {
            if (!r.program().equals(lowerProgram)) {
                continue;
            }
            List<String> positional = positionalArgs(lowerProgram, args);
            boolean subHit = false;
            String hitSub = "";
            for (String sub : r.subcommands()) {
                if (positional.contains(sub)) {
                    subHit = true;
                    hitSub = sub;
                    break;
                }
            }
            boolean flagHit = false;
            if (!r.flags().isEmpty()) {
                for (String f : r.flags()) {
                    if (lowerSegment.contains(f)) {
                        flagHit = true;
                        break;
                    }
                }
            }
            // 有子命令规则时：命中子命令即拦；子命令表为空时：只看开关
            if (subHit || (r.subcommands().isEmpty() && flagHit)) {
                String rule = subHit ? lowerProgram + " " + hitSub : r.label();
                return new Danger(rule, segment.trim(), ruleRisk(lowerProgram, hitSub, r.label(), segment));
            }
        }

        // d) 只读程序 + 该程序专属的危险开关（sed -i / find -delete / sort -o）
        if (READ_ONLY_PROGRAMS.contains(lowerProgram)) {
            for (String m : WRITE_MODIFIERS.getOrDefault(lowerProgram, List.of())) {
                if (lowerSegment.contains(m)) {
                    return new Danger(lowerProgram + m.trim(), segment.trim(),
                            modifierRisk(lowerProgram));
                }
            }
            return null;
        }

        // e) shell 脚本文件：`bash deploy.sh` 这种认不出里面写了什么，
        //    但脚本落在工作区内时已经受路径边界保护，这里放行并留痕。
        if (SHELLS.contains(lowerProgram)) {
            return null;
        }

        // f) 兜底：认不出程序名时，危险词按整 token 匹配（不是子串，
        //    所以 docker-compose.yml 这种文件名不会误伤）
        for (String tok : tokens) {
            String t = basename(tok).toLowerCase(Locale.ROOT);
            Risk r = DANGEROUS_PROGRAMS.get(t);
            if (r != null) {
                return new Danger(t, segment.trim(), r);
            }
        }
        return null;
    }

    /**
     * 子命令规则的风险档。
     *
     * <p>单独一个函数而不是给 {@link Rule} 加字段：规则表是按"程序族"写的，
     * 同一程序下各子命令的后果差别很大（{@code git merge} 推的是别人的分支，
     * {@code git clean -xfd} 删的是本机没提交的东西），把档位和子命令写在一起
     * 才看得清为什么这条要批那条不要。
     */
    private static Risk ruleRisk(String program, String sub, String label, String segment) {
        return switch (program) {
            // 推给别人的必须人点头；改本地历史的能用 reflog 救回来一部分，但仍要批
            case "git" -> switch (sub) {
                case "push" -> Risk.PUBLISH;
                // 快进合并单独一档：它只把分支指针往前挪到已经存在的提交上，
                // 不产生新提交、不丢任何提交，失败也不改变任何东西（--ff-only 保证）。
                //
                // 为什么必须和 push 分开：修复前 merge 与 push 同为 PUBLISH，
                // 于是"在任务分支上同步一下上游"这种最普通的动作要人工批。
                // 实测后果不是多问一次那么轻 —— TASK-10113 就是第一步去
                // `git merge --ff-only origin/v2.x`，撞上审批、没人及时点、
                // 30 分钟后过期，任务直接判失败，一个真实的 bug 一个字节都没改。
                case "merge" -> segment != null && segment.contains("--ff-only")
                        ? Risk.LOCAL_INFRA : Risk.DESTRUCTIVE;
                case "rebase" -> Risk.DESTRUCTIVE;
                default -> Risk.DESTRUCTIVE;
            };
            case "mvn", "gradle", "npm", "pnpm", "yarn" -> Risk.PUBLISH;
            case "pip", "pip3" -> Risk.LOCAL_INFRA;
            case "curl", "wget" -> Risk.PUBLISH;
            case "redis-cli" -> Risk.DESTRUCTIVE;
            default -> switch (label) {
                case "chmod 放开权限" -> Risk.DESTRUCTIVE;
                default -> Risk.DESTRUCTIVE;
            };
        };
    }

    /** 只读程序上那个"把它变成写操作"的开关有多严重。 */
    private static Risk modifierRisk(String program) {
        return switch (program) {
            // sed -i 改的是文件内容，git diff 看得见、能回滚
            case "sed", "sort" -> Risk.WORKSPACE;
            // find -delete / xargs rm 直接删文件；awk system() 等于执行任意命令
            default -> Risk.DESTRUCTIVE;
        };
    }

    /**
     * {@code bash -c "docker compose up"} / {@code sh -c '...'} 这类必须钻进去看。
     *
     * <p>不这么做就等于留了一个"把危险命令包一层就绕过"的口子。
     */
    private Danger analyzeNested(String program, List<String> args) {
        boolean isShell = SHELLS.contains(program);
        boolean isInterp = INTERPRETERS.contains(program);
        if (!isShell && !isInterp) {
            return null;
        }
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (!isScriptFlag(a)) {
                continue;
            }
            if (i + 1 < args.size()) {
                String payload = stripQuotes(args.get(i + 1));
                Danger d = analyze(payload);
                if (d != null) {
                    return d;
                }
                // shell 的载荷还能按命令切段分析；解释器的载荷是任意代码，
                // 切段分析看不出 os.system / shutil.rmtree 这类写法，单独再查一遍。
                if (isInterp) {
                    Danger e = analyzeCodePayload(program, payload);
                    if (e != null) {
                        return e;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 解释器内联代码里的破坏性原语。
     *
     * <p>为什么不能只靠按命令切段：{@code python3 -c 'import os; os.system("rm -rf /")'}
     * 切完段是 {@code import os} 和 {@code os.system(rm -rf /)} 两段，
     * 第二段认不出"程序名"，而危险词的整 token 匹配也匹配不到——
     * 括号和引号把它裹成了一个整体。
     *
     * <p>所以这里退一步：内联代码本来就无法静态判定，那就只认"明确会写/会删/会执行"的原语。
     * 认出来就拦，认不出来放行（真正的事前隔离靠沙箱，这里只防明显的手滑）。
     */
    private Danger analyzeCodePayload(String program, String payload) {
        String p = payload.toLowerCase(Locale.ROOT);
        String[] primitives = {
                "os.system", "os.popen", "subprocess", "shutil.rmtree", "os.remove",
                "os.unlink", "os.rename", "os.rmdir", "os.makedirs",
                "child_process", "execsync", "spawnsync", "fs.unlink", "fs.rm",
                "fs.writefile", "eval(", "exec(", "system("
        };
        for (String x : primitives) {
            if (p.contains(x)) {
                return new Danger(program + " 内联代码", payload.trim(), Risk.DESTRUCTIVE);
            }
        }
        return null;
    }

    /**
     * 这个参数是不是"后面跟一段脚本"的开关。
     *
     * <p>不能只认 {@code -c}：实测这条就漏了 ——
     * {@code env FOO=1 bash -lc 'git push origin main'}，{@code -lc} 是"登录 shell + 执行命令"，
     * 而旧判定只比对 {@code "-c"}，于是里面的 {@code git push} 完全没被看见。
     * shell 的单字符开关可以合并（{@code -lc}、{@code -ic}、{@code -xc}），
     * 所以这里按"短选项且包含 c"识别。
     */
    private static boolean isScriptFlag(String a) {
        if ("--command".equals(a) || "-e".equals(a)) {
            return true;
        }
        if (a == null || a.length() < 2 || a.charAt(0) != '-' || a.startsWith("--")) {
            return false;
        }
        return a.indexOf('c') > 0;
    }

    /** 能执行字符串参数的解释器（{@code python3 -c} 同理）。 */
    private static final List<String> INTERPRETERS = List.of(
            "python", "python2", "python3", "node", "nodejs", "perl", "ruby", "php"
    );

    /** 只是"包一层再执行"的程序，本身不改变命令语义。 */
    private static final List<String> WRAPPERS = List.of(
            "env", "nice", "ionice", "nohup", "time", "timeout", "stdbuf", "chronic", "then"
    );

    /** 是否是 {@code VAR=value} 形式的赋值。 */
    private static boolean isAssignment(String token) {
        int eq = token.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        String name = token.substring(0, eq);
        if (!Character.isJavaIdentifierStart(name.charAt(0)) && name.charAt(0) != '_') {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') {
                return false;
            }
        }
        return true;
    }

    /**
     * 按 {@code ; && || | 换行} 切段，但引号内的分隔符不算。
     *
     * <p>不切段的话 {@code git status | head -5} 会被当成一条命令整体判定，
     * 而其中任一段的危险都会被算到整条头上。
     */
    static List<String> splitSegments(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                cur.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                cur.append(c);
                continue;
            }
            if (c == '\n' || c == ';') {
                out.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            if (c == '&' || c == '|') {
                // && 与 || ：吃掉配对的那个符号
                if (i + 1 < command.length() && command.charAt(i + 1) == c) {
                    i++;
                }
                out.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        out.add(cur.toString());
        out.removeIf(s -> s == null || s.isBlank());
        return out;
    }

    /** 按空白切 token，保留引号内容作为一个整体。 */
    static List<String> tokenize(String segment) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    /**
     * 取出命令行里的"位置参数"（不以 {@code -} 开头的 token）。
     *
     * <p>为什么不再用 {@code firstSubcommand} 只取第一个：{@code redis-cli -h 127.0.0.1 flushall}
     * 里 {@code -h} 是要带值的，只取第一个位置参数会拿到 {@code 127.0.0.1}，
     * 于是 {@code flushall} 逃过子命令规则 —— 这是我第一版留下的真实漏洞。
     *
     * <p>改成"看全部位置参数里有没有该子命令"：{@code git -C /path show} 会得到
     * {@code [/path, show]}，{@code git push origin main} 会得到 {@code [push, origin, main]}，
     * 两者都能正确命中或放过。代价是 {@code git log --oneline -- push} 这种把分支名
     * 当路径参数写的命令会被误拦 —— 宁可多问一次。
     */
    static List<String> positionalArgs(String program, List<String> args) {
        List<String> out = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-")) {
                continue;
            }
            out.add(a.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /** 取第一个非选项参数当子命令（{@code git -C /path show} → {@code show}）。 */
    static String firstSubcommand(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("-")) {
                // git 的全局选项带一个值：-C <path>、-c key=val、--git-dir <path>
                if ("-C".equals(a) || "-c".equals(a) || "--git-dir".equals(a)
                        || "--work-tree".equals(a) || "-n".equals(a)) {
                    i++;
                }
                continue;
            }
            return a.toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static String basename(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        String t = stripQuotes(token.trim());
        int slash = t.lastIndexOf('/');
        return slash >= 0 ? t.substring(slash + 1) : t;
    }

    private static String stripQuotes(String s) {
        if (s == null || s.length() < 2) {
            return s == null ? "" : s;
        }
        if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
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

    private static String truncate(String s, int n) {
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
