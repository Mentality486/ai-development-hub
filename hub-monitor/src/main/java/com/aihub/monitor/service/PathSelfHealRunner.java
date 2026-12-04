package com.aihub.monitor.service;

import com.aihub.common.HubPaths;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动时自愈"写死了别人家用户名"的路径。
 *
 * <p><b>为什么需要这个</b>：{@code database/flyway/V2__agent_registry.sql} 与
 * {@code V8__identity_and_llm.sql} 把 {@code /home/wangchong/.npm-global/bin/claude}、
 * {@code /home/wangchong/ai-hub/identity/profile.md} 这类绝对路径直接写进了 INSERT。
 * 换一台机器（或换一个 Linux 用户）之后这些路径必然不存在，但<b>系统不会报"路径错了"</b>：
 * <ul>
 *   <li>Agent 那边 {@code AgentDiscoveryService.apply()} 只回写 status/version/last_error，
 *       从不修正 {@code executable_path}，于是三个 Agent 全变 {@code NOT_INSTALLED}，
 *       页面上看起来像"没装 claude"，实际是路径指到了别人家；</li>
 *   <li>AI 身份那边更隐蔽 —— {@code IdentityService.appendFile()} 读不到文件时只
 *       {@code log.warn("人格文件不可读，已跳过")} 然后 return，于是「小明」还能说话，
 *       但完全没有性格和规则，第一次用的人只会觉得"这个 AI 不太聪明"，查不出是路径问题。</li>
 * </ul>
 *
 * <p>为什么不改 Flyway 种子：迁移一旦执行过就锁了校验和（{@code validate-on-migrate}），
 * 改 V2/V8 会让所有存量库启动失败。而新加一条迁移也做不到 —— SQL 里拿不到 {@code user.home}，
 * 也没法判断"这个文件到底在不在、能不能执行"。这件事只能在运行时做。
 *
 * <p><b>保守原则</b>（这是整段代码最重要的约束）：只有「旧值确实不可用」且「按当前机器推出来的
 * 新值确实可用」两个条件同时成立才写库。任一边不可用就只记一条 warn，绝不改数据 ——
 * 否则会把有人故意配的特殊路径冲掉，那种破坏事后极难还原。
 *
 * <p><b>顺序</b>：{@code @Order(-2)}，必须排在 {@code AgentDiscoveryRunner} 之前。
 * 那个 Runner 虽然 {@code @Async}，但"提交任务"这个动作发生在它自己的顺序位上；
 * 我们排在它前面，就在任何一次探测之前把路径改对了，不会先在
 * {@code agent_status_history} 里写一条假的 NOT_INSTALLED。
 */
@Component
@Order(-2)
public class PathSelfHealRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PathSelfHealRunner.class);

    private final JdbcTemplate jdbc;

    /** 逃生开关：谁要是特意把 Agent 装在了奇怪的地方，把这个设成 false 即可。 */
    private final boolean enabled;

    public PathSelfHealRunner(JdbcTemplate jdbc,
                              @Value("${aihub.path-heal.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            log.info("路径自愈已关闭（aihub.path-heal.enabled=false）");
            return;
        }
        try {
            healAgents();
        } catch (RuntimeException e) {
            log.warn("Agent 路径自愈失败（不影响启动）：{}", brief(e));
        }
        try {
            healIdentities();
        } catch (RuntimeException e) {
            log.warn("AI 身份路径自愈失败（不影响启动）：{}", brief(e));
        }
    }

    /**
     * Agent 的四个路径列。
     *
     * <p>{@code acp_command} 可能是 {@code "/path/to/opencode acp"} 这种「路径 + 参数」，
     * 所以不能当纯路径判断可执行性，只按前缀替换。
     */
    private void healAgents() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, agent_key, executable_path, acp_command, acp_adapter_path, work_dir "
                        + "FROM agent_registry");
        List<String> changed = new ArrayList<>();
        List<String> stuck = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String key = String.valueOf(row.get("agent_key"));

            String exeOld = str(row.get("executable_path"));
            String exeNew = healExecutable(exeOld);
            if (exeNew != null) {
                // acp_adapter_path 常常与 acp_command 的首段相同，一起换掉省得漏。
                // 注意 retargetXxx 返回 null 表示"不需要动"，必须回落原值 ——
                // 直接把 null 写进去等于把人家配好的路径抹成空。
                String cmdOld = str(row.get("acp_command"));
                String adpOld = str(row.get("acp_adapter_path"));
                String cmdNew = retargetCommand(cmdOld);
                String adpNew = retargetPath(adpOld);
                jdbc.update("UPDATE agent_registry SET executable_path = ?, acp_command = ?, "
                                + "acp_adapter_path = ?, updated_at = NOW() WHERE id = ?",
                        exeNew, cmdNew == null ? cmdOld : cmdNew, adpNew == null ? adpOld : adpNew, id);
                changed.add("agent_registry#" + id + "(" + key + ") " + exeOld + " → " + exeNew);
            } else if (exeOld != null && !isExecutable(exeOld)) {
                // 换机器了，但新位置也没有这个二进制：这是"真的没装"，如实报出来
                String guess = retargetPath(exeOld);
                stuck.add(key + "：" + exeOld + " 不可执行，当前机器预期的位置 "
                        + (guess == null ? exeOld : guess) + " 也没有（用 npm i -g 装上）");
            }

            String wdOld = str(row.get("work_dir"));
            String wdNew = retargetPath(wdOld);
            if (wdNew != null && isDirectory(wdNew)) {
                jdbc.update("UPDATE agent_registry SET work_dir = ?, updated_at = NOW() WHERE id = ?",
                        wdNew, id);
                changed.add("agent_registry#" + id + "(" + key + ") work_dir " + wdOld + " → " + wdNew);
            }
        }

        report("Agent", changed, stuck);
    }

    /**
     * AI 身份的三份人格文件。
     *
     * <p>只换「旧文件读不到、新文件读得到」的。新文件也读不到就别动 ——
     * 留着旧值至少能让 {@link StartupSelfCheck} 和日志把真实路径报出来，
     * 改成另一个同样不存在的路径只会让排查更难。
     */
    private void healIdentities() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, employee_no, profile_path, personality_path, rules_path FROM hub_identity");
        List<String> changed = new ArrayList<>();
        List<String> stuck = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String who = String.valueOf(row.get("employee_no"));

            String pOld = str(row.get("profile_path"));
            String peOld = str(row.get("personality_path"));
            String rOld = str(row.get("rules_path"));

            String profile = healReadable(pOld);
            String personality = healReadable(peOld);
            String rules = healReadable(rOld);
            if (profile == null && personality == null && rules == null) {
                // 一条都没换成：可能是路径都正常（那就什么都不说），
                // 也可能是真的全读不到（那要说清楚，否则新环境里 AI
                // 会「能说话但没性格」，界面上完全看不出来）。
                List<String> broken = new ArrayList<>();
                collectBroken(broken, "profile", pOld);
                collectBroken(broken, "personality", peOld);
                collectBroken(broken, "rules", rOld);
                if (!broken.isEmpty()) {
                    // 别在这里暗示"重登就能重建"——createForUser 只在身份行
                    // 还不存在时才跑，已有身份的文件被删了不会自动补回来。
                    stuck.add(who + "：" + String.join("、", broken)
                            + " 读不到且新位置也没有 —— 小明会缺这段人格（仍能说话，但不守规则）");
                }
                continue;
            }
            jdbc.update("UPDATE hub_identity SET profile_path = COALESCE(?, profile_path), "
                            + "personality_path = COALESCE(?, personality_path), "
                            + "rules_path = COALESCE(?, rules_path), updated_at = NOW(3) WHERE id = ?",
                    profile, personality, rules, id);
            // 只报真变了的字段。一个身份有三份文件，有三条里换一条的，
            // 全报会打出 "profile.md → profile.md" 这种看起来像改坏了的日志。
            StringBuilder detail = new StringBuilder();
            appendChange(detail, "profile", pOld, profile);
            appendChange(detail, "personality", peOld, personality);
            appendChange(detail, "rules", rOld, rules);
            changed.add("hub_identity#" + id + "(" + who + ") " + detail);
        }

        report("AI 身份", changed, stuck);
    }

    /** detail 追加 "字段 old → new"，new 为 null（表示这条不换）就跳过。 */
    private static void appendChange(StringBuilder sb, String field, String old, String now) {
        if (now == null) {
            return;
        }
        if (sb.length() > 0) {
            sb.append("; ");
        }
        sb.append(field).append(' ').append(old).append(" → ").append(now);
    }

    /** 收集「确实读不到、且换到新 home 也读不到」的文件，供 stuck 报告用。 */
    private void collectBroken(List<String> out, String field, String old) {
        if (old == null || old.isBlank() || isReadable(old)) {
            return;
        }
        out.add(field + "(" + old + ")");
    }

    /** 可执行文件：不可执行 且 新位置可执行 才返回新值，否则 null。 */
    private String healExecutable(String old) {
        if (old == null || old.isBlank() || isExecutable(old)) {
            return null;
        }
        String candidate = retargetPath(old);
        return candidate != null && isExecutable(candidate) ? candidate : null;
    }

    /** 普通文件：不可读 且 新位置可读 才返回新值，否则 null。 */
    private String healReadable(String old) {
        if (old == null || old.isBlank() || isReadable(old)) {
            return null;
        }
        String candidate = retargetPath(old);
        return candidate != null && isReadable(candidate) ? candidate : null;
    }

    /*
     * 下面两个探针包一层 try：库里的路径是历史数据，可能带空格、控制字符，
     * 直接 Path.of() 会抛 InvalidPathException 把整个 Runner 打断。
     * "路径怪到解析不了"等价于"这个路径不可用"，不该让自愈整体失败。
     */
    private static boolean isExecutable(String p) {
        try {
            return Files.isExecutable(Path.of(p));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isReadable(String p) {
        try {
            return Files.isReadable(Path.of(p));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isDirectory(String p) {
        try {
            return Files.isDirectory(Path.of(p));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 「路径 + 参数」形式（{@code ".../opencode acp"}），只换首段。 */
    private String retargetCommand(String old) {
        if (old == null || old.isBlank()) {
            return old;
        }
        int sp = old.indexOf(' ');
        if (sp < 0) {
            return retargetPath(old);
        }
        String head = retargetPath(old.substring(0, sp));
        return head == null ? old : head + old.substring(sp);
    }

    /**
     * 把"别人家的绝对路径"换算成"当前机器上的等价路径"。已经是当前机器的就返回 null。
     *
     * <p>两个根必须分开算，混用会把文件指到不存在的地方：
     * <ul>
     *   <li>{@code /home/<user>/ai-hub/...} —— AI Hub 数据目录，受 {@code AI_HUB_HOME}
     *       控制，必须走 {@link HubPaths#home()}；</li>
     *   <li>其余 {@code /home/<user>/...}（典型是 {@code .npm-global/bin}）——
     *       永远跟 {@code user.home} 走，和 {@link HubPaths#npmGlobalBin()} 的口径一致。</li>
     * </ul>
     */
    private String retargetPath(String old) {
        if (old == null) {
            return null;
        }
        String p = old.trim();
        if (p.isEmpty() || !p.startsWith("/")) {
            return null; // 相对路径不归我们管
        }
        String home = System.getProperty("user.home", "/root");
        if (p.equals(home) || p.startsWith(home + "/")) {
            return null; // 已经是当前机器
        }
        String rest = afterUserHome(p);
        if (rest == null) {
            return null; // 不是 /home/* 也不是 /root，不认识，不乱猜
        }
        if (rest.startsWith("/ai-hub/") || rest.equals("/ai-hub")) {
            return HubPaths.home() + rest.substring("/ai-hub".length());
        }
        return home + rest;
    }

    /** 从 {@code /home/alice/x/y} 里取出 {@code /x/y}；不匹配返回 null。 */
    private static String afterUserHome(String p) {
        if (p.equals("/root") || p.startsWith("/root/")) {
            return p.substring("/root".length());
        }
        if (!p.startsWith("/home/")) {
            return null;
        }
        int slash = p.indexOf('/', "/home/".length());
        return slash < 0 ? "" : p.substring(slash);
    }

    private void report(String what, List<String> changed, List<String> stuck) {
        if (!changed.isEmpty()) {
            // 一条汇总 + 逐条明细：启动日志里能一眼看到"这次换了什么"，
            // 而不是翻十行散落的 UPDATE。
            log.info("路径自愈：修正了 {} 条 {} 路径 → {}", changed.size(), what, String.join("; ", changed));
        }
        for (String s : stuck) {
            log.warn("路径自愈：{} 无法自动修正 —— {}", what, s);
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName()
                : (m.length() > 160 ? m.substring(0, 160) + "…" : m);
    }
}
