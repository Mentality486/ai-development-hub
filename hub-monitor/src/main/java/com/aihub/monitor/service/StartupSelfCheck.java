package com.aihub.monitor.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 启动自检：把"系统现在能不能干活"一次性说清楚。
 *
 * <p>为什么要有它：WSL 关掉再开、Windows 重启、MySQL 容器没起来 —— 这些情况下服务会正常启动
 * （Spring 起来了、端口在听、健康检查返回 200），但一个任务也跑不了。以前只能靠人一个个页面点过去看，
 * 往往等到 Agent 执行超时才发现 Redis 根本没连上。
 *
 * <p>设计原则：**只读不写、只报不修**。自检绝不能顺手改状态 ——
 * 一个"检查"动作把数据改了，之后的排查就全乱了。
 */
@Service
public class StartupSelfCheck {

    private final JdbcTemplate jdbc;

    public StartupSelfCheck(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单项检查结果。level 用 ok/warn/bad，前端按颜色渲染。 */
    public record Item(String name, String level, String detail, String fix) {
    }

    /** 整体结果。ready 为 false 时说明有阻断项。 */
    public record Report(boolean ready, List<Item> items, int okCount, int warnCount, int badCount) {
    }

    private static final String OK = "ok";
    private static final String WARN = "warn";
    private static final String BAD = "bad";

    public Report run() {
        List<Item> items = new ArrayList<>();
        items.add(checkDatabase());
        items.add(checkFlyway());
        items.add(checkAgents());
        items.add(checkDispatchable());
        items.add(checkStuckTasks());
        items.add(checkChannel());
        items.add(checkOrphans());

        int ok = 0;
        int warn = 0;
        int bad = 0;
        for (Item i : items) {
            switch (i.level()) {
                case OK -> ok++;
                case WARN -> warn++;
                default -> bad++;
            }
        }
        // 只要有一项 bad 就不能算可干活：数据库连不上、一个 Agent 都用不了，接了任务也是白接
        return new Report(bad == 0, items, ok, warn, bad);
    }

    private Item checkDatabase() {
        try {
            Integer n = jdbc.queryForObject("SELECT 1", Integer.class);
            return new Item("数据库", OK, "连接正常" + (n != null ? "" : "（返回值异常）"), null);
        } catch (RuntimeException e) {
            return new Item("数据库", BAD, "连不上：" + brief(e),
                    "确认容器在跑：docker ps | grep aihub-mysql；再 bash deploy/start.sh storage");
        }
    }

    /**
     * 迁移是否跟代码同步。
     *
     * <p>这条检查是因为踩过一次：V14 漏拷到 classpath，应用正常启动、日志干净，
     * 直到用户点记忆功能才报"表不存在"。代码版本对不上是静默故障，必须主动报出来。
     */
    private Item checkFlyway() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1", Integer.class);
            Integer failed = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0", Integer.class);
            if (failed != null && failed > 0) {
                return new Item("数据库迁移", BAD, "有 " + failed + " 条迁移执行失败",
                        "run 日志里搜 Migration，修好 SQL 后重启；失败的迁移必须先手工清理才能重跑");
            }
            return new Item("数据库迁移", OK, "已应用 " + (n == null ? 0 : n) + " 条，无失败", null);
        } catch (RuntimeException e) {
            return new Item("数据库迁移", BAD, "读不到 flyway_schema_history：" + brief(e),
                    "库可能是空的或不是 Hub 的库，检查 MYSQL_DATABASE 配置");
        }
    }

    private Item checkAgents() {
        try {
            Integer total = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_registry WHERE enabled = 1", Integer.class);
            Integer online = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 "
                            + "AND status IN ('ONLINE','CONNECTABLE')", Integer.class);
            int t = total == null ? 0 : total;
            int o = online == null ? 0 : online;
            if (t == 0) {
                return new Item("Agent", BAD, "一个启用的 Agent 都没有",
                        "去「Agent 管理」点「重新发现」，或确认 claude/codex/opencode 已安装");
            }
            if (o == 0) {
                return new Item("Agent", BAD, t + " 个已启用，但 0 个在线",
                        "去「Agent 管理」逐个点「检查」，看具体是未安装、未认证还是 ACP 连不上");
            }
            if (o < t) {
                return new Item("Agent", WARN, t + " 个已启用，" + o + " 个在线",
                        "离线的那些暂时接不了活，去「Agent 管理」看原因");
            }
            return new Item("Agent", OK, t + " 个已启用，全部在线", null);
        } catch (RuntimeException e) {
            return new Item("Agent", WARN, "统计失败：" + brief(e), null);
        }
    }

    /** 在线但都满载，跟一个都没有是两种不同的病，要分开报。 */
    private Item checkDispatchable() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 "
                            + "AND status IN ('ONLINE','CONNECTABLE') "
                            + "AND (current_sessions IS NULL OR max_concurrency IS NULL "
                            + "     OR current_sessions < max_concurrency)", Integer.class);
            int c = n == null ? 0 : n;
            if (c > 0) {
                return new Item("可调度", OK, c + " 个 Agent 现在能接任务", null);
            }
            return new Item("可调度", WARN, "0 个 Agent 能接任务（都在满载或离线）",
                    "等当前任务跑完；若一直满载，去「Agent 管理」调高最大并发");
        } catch (RuntimeException e) {
            return new Item("可调度", WARN, "统计失败：" + brief(e), null);
        }
    }

    /**
     * 卡在推进中且很久没动的任务。
     *
     * <p>60 分钟这个阈值不是拍脑袋：单步超时默认 30 分钟，超过两倍还没动静，
     * 基本就是执行器已经死了而库里的状态没被更新。
     */
    private Item checkStuckTasks() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM hub_task WHERE status IN "
                            + "('ANALYZING','QUEUED','RUNNING','VERIFYING') "
                            + "AND updated_at < DATE_SUB(NOW(), INTERVAL 60 MINUTE)", Integer.class);
            int c = n == null ? 0 : n;
            if (c == 0) {
                return new Item("任务", OK, "没有卡住的任务", null);
            }
            return new Item("任务", WARN, c + " 个任务超过 1 小时没有进展",
                    "去「任务管理」看日志；确认确实卡死了就点「重试」，它会重新入队");
        } catch (RuntimeException e) {
            return new Item("任务", WARN, "统计失败：" + brief(e), null);
        }
    }

    private Item checkChannel() {
        try {
            Integer creds = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM hub_channel_credential WHERE enabled = 1", Integer.class);
            if (creds == null || creds == 0) {
                return new Item("微信", WARN, "还没有登录凭据，微信入口不可用",
                        "去「微信连接」点「扫码登录」；只用 Web 后台的话可以忽略这条");
            }
            Integer broken = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM hub_channel_credential WHERE enabled = 1 "
                            + "AND last_error IS NOT NULL AND last_error <> ''", Integer.class);
            int b = broken == null ? 0 : broken;
            if (b > 0) {
                return new Item("微信", WARN, "有 " + b + " 个凭据最近报过错",
                        "去「微信连接」点「检查连接」看原因；登录过期就重新扫码");
            }
            return new Item("微信", OK, "凭据正常", null);
        } catch (RuntimeException e) {
            return new Item("微信", WARN, "统计失败（表可能还没建）：" + brief(e), null);
        }
    }

    /**
     * 上次遗留的 Agent 进程。
     *
     * <p>启动时 {@code OrphanProcessReaper} 会自动清，这里再查一遍是为了把结果呈现给人看 ——
     * 清了多少、清没清掉，用户应该知道，而不是只在日志里。
     */
    private Item checkOrphans() {
        try {
            ProcessHandle.current().children().count();
            long orphans = ProcessHandle.allProcesses()
                    .filter(p -> p.parent().map(h -> h.pid() == 1L).orElse(false))
                    .filter(p -> p.info().commandLine()
                            .map(c -> c.contains("codex-acp") || c.contains("claude-agent-acp")
                                    || c.contains("/opencode"))
                            .orElse(false))
                    .count();
            if (orphans == 0) {
                return new Item("残留进程", OK, "没有上次遗留的 Agent 进程", null);
            }
            return new Item("残留进程", WARN, "还有 " + orphans + " 个 Agent 进程没清掉",
                    "这些进程占内存但没有归属，可手工清理：ps -eo pid,ppid,cmd | grep -E 'codex-acp|claude-agent-acp'");
        } catch (RuntimeException e) {
            return new Item("残留进程", WARN, "检查失败：" + brief(e), null);
        }
    }

    /** 异常信息压成一行，避免把整段堆栈塞进页面。 */
    private static String brief(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isBlank()) {
            return t.getClass().getSimpleName();
        }
        return m.length() > 160 ? m.substring(0, 160) + "…" : m;
    }

    /** 给 /api/monitor/self-check 用的扁平视图。 */
    public Map<String, Object> asMap(Report r) {
        return Map.of(
                "ready", r.ready(),
                "okCount", r.okCount(),
                "warnCount", r.warnCount(),
                "badCount", r.badCount(),
                "items", r.items());
    }
}
