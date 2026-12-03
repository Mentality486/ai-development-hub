package com.aihub.monitor.service;

import com.aihub.monitor.vo.Alert;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 系统监控。
 *
 * <p><b>设计原则：这个模块不新增任何状态</b>。所有数字都从已有表算出来，
 * 不缓存、不落快照表。理由是缓存的监控数据会骗人 —— 页面显示"3 个任务运行中"
 * 而实际早就挂了，比不显示更糟。
 *
 * <p><b>为什么用 JdbcTemplate 而不是各模块的 Service</b>：监控要横跨
 * Agent / 任务 / 审批 / 渠道 / 记忆五个模块，逐个注入 Service 会让 hub-monitor
 * 依赖全部业务模块（以及它们的依赖），模块图立刻变成一团。这里只需要读，
 * 手写只读 SQL 反而更清楚，也不会因为某个模块的内部改动而连带编译失败。
 *
 * <p><b>告警必须有 hint</b>：见 {@link Alert}。
 */
@Service
public class MonitorService {

    // 只读：这里绝不缓存任何统计结果。
    // 缓存监控数据会骗人 —— 页面显示「3 个任务运行中」而实际早挂了，
    // 比不显示更糟。所有数字都在每次请求时现查。

    private static final Logger log = LoggerFactory.getLogger(MonitorService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbc;

    public MonitorService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 总览。
     *
     * <p>一次查完，前端刷新 Dashboard 只发一个请求。分成五六个接口会让
     * 页面出现"Agent 卡片已经刷新了但任务卡片还是旧的"这类错觉。
     */
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("generatedAt", LocalDateTime.now().format(FMT));
        m.put("agents", agentStats());
        m.put("tasks", taskStats());
        m.put("runs", runStats());
        m.put("approvals", approvalStats());
        m.put("channels", channelStats());
        m.put("memory", memoryStats());
        m.put("alerts", alerts());
        return m;
    }

    // ------------------------------------------------------------------ Agent

    public Map<String, Object> agentStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", count("SELECT COUNT(*) FROM agent_registry"));

        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of("NOT_INSTALLED", "INSTALLED", "UNAUTHENTICATED", "CONNECTABLE",
                "ONLINE", "BUSY", "OFFLINE", "ERROR", "UNSUPPORTED")) {
            byStatus.put(s, 0);
        }
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT status, COUNT(*) AS c FROM agent_registry GROUP BY status")) {
            Object k = row.get("status");
            Object v = row.get("c");
            if (k != null && v instanceof Number n) {
                byStatus.put(String.valueOf(k), n.intValue());
            }
        }
        m.put("byStatus", byStatus);

        // "能接任务"的定义要和调度器一致：启用 + 可调度状态 + 还有空位。
        // 只按状态算会高估 —— 一个 ONLINE 但并发已满的 Agent 接不了新活。
        m.put("dispatchable", count(
                "SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 "
                        + "AND status IN ('ONLINE','CONNECTABLE') "
                        + "AND (current_sessions IS NULL OR max_concurrency IS NULL "
                        + "     OR current_sessions < max_concurrency)"));
        m.put("busy", byStatus.getOrDefault("BUSY", 0));
        m.put("error", byStatus.getOrDefault("ERROR", 0));
        m.put("offline", byStatus.getOrDefault("OFFLINE", 0));

        Map<String, Object> sessions = new LinkedHashMap<>();
        sessions.put("current", count("SELECT COALESCE(SUM(current_sessions),0) FROM agent_registry"));
        sessions.put("max", count("SELECT COALESCE(SUM(max_concurrency),0) FROM agent_registry"));
        m.put("sessions", sessions);

        // 成功率按历史累计算，注意除零
        int ok = count("SELECT COALESCE(SUM(success_count),0) FROM agent_registry");
        int bad = count("SELECT COALESCE(SUM(fail_count),0) FROM agent_registry");
        Map<String, Object> rate = new LinkedHashMap<>();
        rate.put("success", ok);
        rate.put("fail", bad);
        rate.put("percent", ok + bad == 0 ? null : Math.round(ok * 1000.0 / (ok + bad)) / 10.0);
        m.put("successRate", rate);

        m.put("rows", jdbc.queryForList(
                "SELECT agent_key, display_name, status, model, model_override, current_sessions, "
                        + "max_concurrency, last_heartbeat_at, last_error "
                        + "FROM agent_registry ORDER BY id"));
        return m;
    }

    // ------------------------------------------------------------------- 任务

    public Map<String, Object> taskStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of("CREATED", "ANALYZING", "WAITING_APPROVAL", "QUEUED", "RUNNING",
                "VERIFYING", "SUCCESS", "FAILED", "CANCELLED", "PAUSED")) {
            byStatus.put(s, 0);
        }
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT status, COUNT(*) AS c FROM hub_task GROUP BY status")) {
            Object k = row.get("status");
            Object v = row.get("c");
            if (k != null && v instanceof Number n) {
                byStatus.put(String.valueOf(k), n.intValue());
            }
        }
        m.put("byStatus", byStatus);
        m.put("total", byStatus.values().stream().mapToInt(Integer::intValue).sum());
        m.put("today", count("SELECT COUNT(*) FROM hub_task WHERE DATE(created_at) = CURDATE()"));
        m.put("running", count("SELECT COUNT(*) FROM hub_task WHERE status IN ('ANALYZING','RUNNING','VERIFYING')"));
        m.put("queued", byStatus.getOrDefault("QUEUED", 0));
        m.put("failed", byStatus.getOrDefault("FAILED", 0));
        m.put("success", byStatus.getOrDefault("SUCCESS", 0));

        // 近 7 天完成数，给趋势图。没有数据的日子补 0，否则折线图会跳过空档。
        m.put("daily", dailyTasks(7));
        m.put("recent", jdbc.queryForList(
                "SELECT task_no, title, status, task_type, complexity, started_at, finished_at, "
                        + "error_message FROM hub_task ORDER BY id DESC LIMIT 10"));
        return m;
    }

    private List<Map<String, Object>> dailyTasks(int days) {
        // 一次查完三列，不要按天循环查 —— 7 天就 7 次往返，而这里只是首页的一个小图。
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT DATE(created_at) AS d, COUNT(*) AS c, "
                        + "SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END) AS s, "
                        + "SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END) AS f "
                        + "FROM hub_task "
                        + "WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL ? DAY) GROUP BY DATE(created_at)", days);
        Map<String, Map<String, Object>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            byDay.put(String.valueOf(r.get("d")), r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        var today = java.time.LocalDate.now();
        for (int i = days - 1; i >= 0; i--) {
            String d = today.minusDays(i).toString();
            Map<String, Object> src = byDay.get(d);
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("date", d);
            one.put("count", num(src, "c"));
            // day/total/success/failed 是给趋势图用的明确命名。
            // 原先只给 date/count，前端按 success/failed 取，取到 undefined，
            // 柱高算出来是 NaN —— 图就成了空白，只剩图例，看着像"没有数据"。
            one.put("day", d);
            one.put("total", num(src, "c"));
            one.put("success", num(src, "s"));
            one.put("failed", num(src, "f"));
            out.add(one);
        }
        return out;
    }

    /**
     * 从结果行里取一个整数，缺失或为 null 时返回 0。
     *
     * <p>不直接 {@code ((Number) row.get(k)).intValue()}：SQL 的聚合列
     * 在某些驱动/某些行上会缺席，而这里拿到 null 会抛 NPE 把整张趋势图
     * 打成空白。图上"某天是 0"和"整张图崩了"是两种完全不同的观感，
     * 前者用户能理解，后者只会让人以为监控坏了。
     */
    private static int num(Map<String, Object> row, String key) {
        if (row == null) {
            return 0;
        }
        Object v = row.get(key);
        return v instanceof Number n ? n.intValue() : 0;
    }

    // -------------------------------------------------------------- Agent 执行

    public Map<String, Object> runStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", count("SELECT COUNT(*) FROM agent_run WHERE status = 'RUNNING'"));
        m.put("today", count("SELECT COUNT(*) FROM agent_run WHERE DATE(created_at) = CURDATE()"));
        m.put("total", count("SELECT COUNT(*) FROM agent_run"));
        m.put("failedToday", count(
                "SELECT COUNT(*) FROM agent_run WHERE status = 'FAILED' AND DATE(created_at) = CURDATE()"));

        // 空执行的次数 —— 状态是 SUCCESS 但 output 为空，等于白跑一次。
        // 这个指标能提前发现"Agent 返回 200 但什么都没干"，是噪音过滤那类问题的探针。
        m.put("emptyOutputToday", count(
                "SELECT COUNT(*) FROM agent_run WHERE status = 'SUCCESS' "
                        + "AND (output IS NULL OR output = '') AND DATE(created_at) = CURDATE()"));

        m.put("avgDurationMs", jdbc.queryForObject(
                "SELECT COALESCE(ROUND(AVG(duration_ms)),0) FROM agent_run "
                        + "WHERE status = 'SUCCESS' AND duration_ms IS NOT NULL "
                        + "AND created_at >= DATE_SUB(NOW(), INTERVAL 1 DAY)", Long.class));

        m.put("tokensToday", jdbc.queryForObject(
                "SELECT COALESCE(SUM(total_tokens),0) FROM agent_run WHERE DATE(created_at) = CURDATE()",
                Long.class));

        m.put("recent", jdbc.queryForList(
                "SELECT run_no, agent_key, status, stop_reason, total_tokens, duration_ms, "
                        + "files_changed, error, created_at FROM agent_run ORDER BY id DESC LIMIT 10"));
        return m;
    }

    public List<Map<String, Object>> agentRows() {
        return jdbc.queryForList(
                "SELECT a.agent_key, a.display_name, a.status, a.current_sessions, a.max_concurrency, "
                        + "a.last_heartbeat_at, a.last_checked_at, a.last_error, "
                        + "  (SELECT COUNT(*) FROM agent_run r WHERE r.agent_id = a.id "
                        + "     AND r.status = 'RUNNING') AS running_runs, "
                        + "  (SELECT COUNT(*) FROM agent_run r WHERE r.agent_id = a.id "
                        + "     AND r.status = 'SUCCESS' AND DATE(r.created_at) = CURDATE()) AS today_ok, "
                        + "  (SELECT COUNT(*) FROM agent_run r WHERE r.agent_id = a.id "
                        + "     AND r.status = 'FAILED' AND DATE(r.created_at) = CURDATE()) AS today_fail "
                        + "FROM agent_registry a ORDER BY a.id");
    }

    public List<Map<String, Object>> taskRows(String status, int limit) {
        int lim = Math.min(Math.max(1, limit), 200);
        if (status == null || status.isBlank()) {
            return jdbc.queryForList(
                    "SELECT task_no, title, status, task_type, complexity, started_at, finished_at "
                            + "FROM hub_task ORDER BY id DESC LIMIT ?", lim);
        }
        return jdbc.queryForList(
                "SELECT task_no, title, status, task_type, complexity, started_at, finished_at "
                        + "FROM hub_task WHERE status = ? ORDER BY id DESC LIMIT ?", status, lim);
    }

    // --------------------------------------------------------------- 审批/渠道

    public Map<String, Object> approvalStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pending", count("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING'"));
        m.put("critical", count(
                "SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' "
                        + "AND risk_level IN ('HIGH','CRITICAL')"));
        m.put("today", count("SELECT COUNT(*) FROM hub_approval WHERE DATE(created_at) = CURDATE()"));
        // 快过期的待办：30 分钟内到期还没处理的，页面要优先顶出来
        m.put("expiringSoon", count(
                "SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' "
                        + "AND expire_at IS NOT NULL AND expire_at <= DATE_ADD(NOW(), INTERVAL 30 MINUTE)"));
        return m;
    }

    public Map<String, Object> channelStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", count("SELECT COUNT(*) FROM hub_channel"));
        // 渠道的"在线"只能看 CONNECTED。
        //
        // 这里原来查的是 status = 'ONLINE'，但 hub_channel 的状态取值是
        // CONNECTED / DISCONNECTED / ERROR / DISABLED（见 HubChannel.STATUS_*），
        // 没有任何一条代码会把状态写成 ONLINE —— 于是这个计数恒为 0，
        // 首页那张卡永远显示「未登录」，而「微信连接」页读的是凭据状态、
        // 显示「已连接」。同一件事两个页面两个说法，用户不知道该信哪个。
        m.put("online", count("SELECT COUNT(*) FROM hub_channel WHERE status = 'CONNECTED'"));
        m.put("messagesToday", count(
                "SELECT COUNT(*) FROM hub_message WHERE DATE(created_at) = CURDATE()"));
        m.put("inboundToday", count(
                "SELECT COUNT(*) FROM hub_message WHERE direction = 'IN' AND DATE(created_at) = CURDATE()"));
        m.put("outboundToday", count(
                "SELECT COUNT(*) FROM hub_message WHERE direction = 'OUT' AND DATE(created_at) = CURDATE()"));
        // 没被回复的入站消息：用户发了话却石沉大海，比报错更伤信任。
        //
        // hub_message 上没有 channel_id —— 渠道挂在 hub_channel_session 上
        // （一条会话属于一个渠道，消息属于一条会话）。所以要 JOIN 两次：
        // 入站那条自己的会话拿 channel_id，再去比"同渠道有没有更晚的 OUT"。
        // 之前这里直接写 o.channel_id = i.channel_id，实测库报
        // `ERROR 1054 (42S22): Unknown column 'o.channel_id' in 'where clause'`，
        // 而单测用的是桩库、从不校验 SQL，所以这个错只会在线上日志里出现。
        m.put("unansweredToday", count(
                "SELECT COUNT(*) FROM hub_message i "
                        + "JOIN hub_channel_session si ON si.id = i.session_id "
                        + "WHERE i.direction = 'IN' AND DATE(i.created_at) = CURDATE() "
                        + "AND NOT EXISTS ("
                        + "  SELECT 1 FROM hub_message o "
                        + "  JOIN hub_channel_session so ON so.id = o.session_id "
                        + "  WHERE o.direction = 'OUT' AND so.channel_id = si.channel_id "
                        + "  AND o.created_at > i.created_at "
                        + "  AND o.created_at < DATE_ADD(i.created_at, INTERVAL 5 MINUTE))"));
        m.put("rows", jdbc.queryForList(
                "SELECT channel_key, display_name, status, transport, last_error, last_heartbeat_at "
                        + "FROM hub_channel ORDER BY id"));
        return m;
    }

    public Map<String, Object> memoryStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Integer> byScope = new LinkedHashMap<>();
        for (String s : List.of("SYSTEM", "USER", "PROJECT", "AGENT", "TASK")) {
            byScope.put(s, 0);
        }
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT scope, COUNT(*) AS c FROM hub_memory WHERE status = 'ACTIVE' GROUP BY scope")) {
                Object k = row.get("scope");
                Object v = row.get("c");
                if (k != null && v instanceof Number n) {
                    byScope.put(String.valueOf(k), n.intValue());
                }
            }
            m.put("byScope", byScope);
            m.put("active", byScope.values().stream().mapToInt(Integer::intValue).sum());
            m.put("archived", count("SELECT COUNT(*) FROM hub_memory WHERE status = 'ARCHIVED'"));
            m.put("totalHits", jdbc.queryForObject(
                    "SELECT COALESCE(SUM(hit_count),0) FROM hub_memory", Long.class));
        } catch (Exception e) {
            // 记忆模块还没起来（表不存在）时不能让整个监控页挂掉
            log.warn("统计记忆失败：{}", e.getMessage());
            m.put("byScope", byScope);
            m.put("active", 0);
            m.put("archived", 0);
            m.put("totalHits", 0L);
        }
        return m;
    }

    // ------------------------------------------------------------------ 告警

    /**
     * 汇总当前需要人处理的问题。
     *
     * <p>这个列表是 Dashboard 最上面的那条横幅的数据源。判定顺序按"影响面"排：
     * 没 Agent 可用 > 有任务卡住 > 有高危审批等着 > Agent 报错 > 渠道异常。
     */
    public List<Alert> alerts() {
        List<Alert> out = new ArrayList<>();

        int enabledAgents = count("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1");
        int dispatchable = count(
                "SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 "
                        + "AND status IN ('ONLINE','CONNECTABLE') "
                        + "AND (current_sessions IS NULL OR max_concurrency IS NULL "
                        + "     OR current_sessions < max_concurrency)");
        if (enabledAgents == 0) {
            out.add(Alert.critical("NO_AGENT", "没有任何启用的 Agent",
                    "去「Agent 管理」重新探测，或检查 npm 全局包是否还在"));
        } else if (dispatchable == 0) {
            out.add(Alert.critical("NO_DISPATCHABLE", "所有 Agent 都不可调度",
                    "新任务会一直排队。检查 Agent 状态与认证，或调高并发上限"));
        }

        // 卡住的任务：推进中状态超过 1 小时没有任何更新
        List<Map<String, Object>> stuck = jdbc.queryForList(
                "SELECT task_no, status, TIMESTAMPDIFF(MINUTE, updated_at, NOW()) AS mins "
                        + "FROM hub_task WHERE status IN ('ANALYZING','RUNNING','VERIFYING') "
                        + "AND updated_at < DATE_SUB(NOW(), INTERVAL 60 MINUTE) ORDER BY updated_at LIMIT 5");
        if (!stuck.isEmpty()) {
            String nos = stuck.stream().map(r -> String.valueOf(r.get("task_no")))
                    .reduce((a, b) -> a + "、" + b).orElse("");
            out.add(Alert.warn("STUCK_TASK", "有 " + stuck.size() + " 个任务长时间没有进展：" + nos,
                    "去任务详情看日志；确认 Agent 已经不动了可以用「取消」再「重试」"));
        }

        int critApprovals = count(
                "SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND risk_level IN ('HIGH','CRITICAL')");
        if (critApprovals > 0) {
            out.add(Alert.warn("APPROVAL", "有 " + critApprovals + " 张高危审批单待处理",
                    "去「审批中心」逐条看命令原文再决定，别批量点通过"));
        }
        int expiring = count(
                "SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' "
                        + "AND expire_at IS NOT NULL AND expire_at <= DATE_ADD(NOW(), INTERVAL 30 MINUTE)");
        if (expiring > 0) {
            out.add(Alert.info("APPROVAL_EXPIRING", "有 " + expiring + " 张审批单 30 分钟内到期",
                    "到期会自动失效，挂着的 Agent 执行会被拒绝。要批就现在批"));
        }

        List<Map<String, Object>> errored = jdbc.queryForList(
                "SELECT agent_key, display_name, last_error FROM agent_registry "
                        + "WHERE status = 'ERROR' AND enabled = 1");
        for (Map<String, Object> r : errored) {
            out.add(Alert.warn("AGENT_ERROR", "Agent「" + r.get("display_name") + "」处于异常",
                    String.valueOf(r.get("last_error"))));
        }

        int emptyOutput = count(
                "SELECT COUNT(*) FROM agent_run WHERE status = 'SUCCESS' "
                        + "AND (output IS NULL OR output = '') AND DATE(created_at) = CURDATE()");
        if (emptyOutput > 0) {
            out.add(Alert.warn("EMPTY_OUTPUT", "今天有 " + emptyOutput + " 次执行返回成功但输出为空",
                    "这通常意味着 Agent 提前退出或输出被过滤掉了，去执行记录里看那几次的日志"));
        }

        int failedToday = count(
                "SELECT COUNT(*) FROM agent_run WHERE status = 'FAILED' AND DATE(created_at) = CURDATE()");
        if (failedToday >= 3) {
            out.add(Alert.warn("RUN_FAILURES", "今天累计 " + failedToday + " 次执行失败",
                    "去执行记录看是否同一个错误反复出现；连续失败多半是配置问题"));
        }

        // 同 channelStats() 里的写法：hub_message 上没有 channel_id，渠道挂在
        // hub_channel_session 上，必须 JOIN 两次才能比较"同渠道有没有更晚的 OUT"。
        // 这里曾经漏改，一直是 `Unknown column 'o.channel_id'`，被 count() 吞成 0 ——
        // 于是「有消息没人回」这条告警从来没触发过，页面看着一切正常。
        int unanswered = count(
                "SELECT COUNT(*) FROM hub_message i "
                        + "JOIN hub_channel_session si ON si.id = i.session_id "
                        + "WHERE i.direction = 'IN' AND DATE(i.created_at) = CURDATE() "
                        + "AND NOT EXISTS ("
                        + "  SELECT 1 FROM hub_message o "
                        + "  JOIN hub_channel_session so ON so.id = o.session_id "
                        + "  WHERE o.direction = 'OUT' AND so.channel_id = si.channel_id "
                        + "  AND o.created_at > i.created_at "
                        + "  AND o.created_at < DATE_ADD(i.created_at, INTERVAL 5 MINUTE))");
        if (unanswered > 0) {
            out.add(Alert.warn("UNANSWERED", "今天有 " + unanswered + " 条微信消息没收到回复",
                    "去看「微信连接」的消息记录，可能是发送者不在白名单或通道掉线"));
        }

        out.sort(java.util.Comparator.comparingInt(Alert::weight));
        return out;
    }

    /** 计数辅助。表不存在时返回 0 而不是抛异常 —— 监控页不该因为一个模块没部署就白屏。 */
    private int count(String sql, Object... args) {
        try {
            Integer n = jdbc.queryForObject(sql, Integer.class, args);
            return n == null ? 0 : n;
        } catch (Exception e) {
            log.warn("监控统计失败：{}｜{}", sql, e.getMessage());
            return 0;
        }
    }
}
