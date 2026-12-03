package com.aihub.monitor.service;

import com.aihub.monitor.vo.Alert;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 监控汇总的行为测试。
 *
 * <p><b>为什么不测 SQL 文本</b>：断言 "SQL 里包含 DATE_SUB" 只能证明代码没被改动，
 * 证明不了行为对。这里用 {@link StubDb} 模拟数据库返回值，测的是
 * "给定这样的库状态，页面会看到什么"。
 *
 * <p>覆盖三个真正会出问题的点：
 * <ol>
 *   <li><b>表不存在不能白屏</b> —— 模块分批上线，监控页是最先被打开的那个；</li>
 *   <li><b>告警排序</b> —— 严重的必须在最上面，否则横幅等于没有；</li>
 *   <li><b>趋势图补零</b> —— 没有数据的日子要占位，不然折线会把 7 天画成 3 天。</li>
 * </ol>
 */
class MonitorServiceTest {

    /**
     * 极简假库：按 SQL 片段命中返回预设值，未命中返回 0 / 空表。
     *
     * <p>规则按加入顺序匹配，所以<b>具体的片段要排在前面</b>（"enabled = 1 AND status IN"
     * 必须先于 "FROM agent_registry" 命中）。
     */
    private static final class StubDb {
        private record Rule(String contains, Object value) {
        }

        private final List<Rule> rules = new ArrayList<>();
        /** 每次调用的实际入参，供"参数有没有传错位"这类断言使用。 */
        private final List<java.lang.reflect.Method> methods = new ArrayList<>();
        private final List<Object[]> args = new ArrayList<>();

        StubDb with(String contains, Object value) {
            rules.add(new Rule(contains, value));
            return this;
        }

        /** 所有 queryForObject 调用的入参快照。 */
        List<Object[]> queryForObjectArgs() {
            List<Object[]> out = new ArrayList<>();
            for (int i = 0; i < methods.size(); i++) {
                if ("queryForObject".equals(methods.get(i).getName())) {
                    out.add(args.get(i));
                }
            }
            return out;
        }

        JdbcTemplate build() {
            return mock(JdbcTemplate.class, inv -> {
                methods.add(inv.getMethod());
                args.add(inv.getArguments());
                String sql = inv.getArgument(0);
                Object hit = null;
                for (Rule r : rules) {
                    if (sql.contains(r.contains())) {
                        hit = r.value();
                        break;
                    }
                }
                String method = inv.getMethod().getName();
                if ("queryForList".equals(method)) {
                    if (hit instanceof List<?> l) {
                        return l;
                    }
                    // 默认空结果：让 overview 能在"什么数据都没有"的库上跑通
                    return new ArrayList<>();
                }
                if ("queryForObject".equals(method)) {
                    if (hit instanceof RuntimeException e) {
                        throw e;
                    }
                    if (hit == null) {
                        return null;
                    }
                    return hit;
                }
                return null;
            });
        }
    }

    private MonitorService serviceWith(StubDb db) {
        return new MonitorService(db.build());
    }

    @Test
    @DisplayName("表不存在时统计返回 0 而不是抛异常 —— 监控页不能因为某个模块没上线就白屏")
    void missingTableIsTolerated() {
        StubDb db = new StubDb().with("hub_memory", new org.springframework.jdbc.BadSqlGrammarException(
                null, "SELECT 1", new java.sql.SQLException("Table 'ai_hub.hub_memory' doesn't exist")));

        var stats = serviceWith(db).memoryStats();

        assertEquals(0, stats.get("active"));
        assertEquals(0, stats.get("archived"));
        // 五个层次仍要都在，前端才不会因为缺 key 而显示 undefined
        @SuppressWarnings("unchecked")
        Map<String, Integer> byScope = (Map<String, Integer>) stats.get("byScope");
        assertEquals(5, byScope.size());
    }

    @Test
    @DisplayName("一个启用的 Agent 都没有 → 最高级别告警")
    void noEnabledAgentIsCritical() {
        StubDb db = new StubDb()
                .with("hub_memory", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 AND status IN", 0)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND risk_level IN", 0)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND expire_at", 0)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING'", 0)
                .with("status = 'ERROR' AND enabled = 1", new ArrayList<>())
                .with("FROM hub_task WHERE status IN", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1", 0);

        List<Alert> alerts = serviceWith(db).alerts();

        assertEquals(Alert.LEVEL_CRITICAL, alerts.get(0).level());
        assertEquals("NO_AGENT", alerts.get(0).kind());
        assertTrue(alerts.get(0).hint().contains("Agent 管理"), "告警要指明去哪修：" + alerts.get(0).hint());
    }

    @Test
    @DisplayName("有 Agent 启用但全都满并发 → 单独一条「不可调度」而不是「没有 Agent」")
    void noDispatchableIsDistinctFromNoAgent() {
        StubDb db = new StubDb()
                .with("hub_memory", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 AND status IN", 0)
                .with("status = 'ERROR' AND enabled = 1", new ArrayList<>())
                .with("FROM hub_task WHERE status IN", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1", 3);

        List<Alert> alerts = serviceWith(db).alerts();

        assertEquals("NO_DISPATCHABLE", alerts.get(0).kind());
        assertEquals(Alert.LEVEL_CRITICAL, alerts.get(0).level());
    }

    @Test
    @DisplayName("告警按严重程度排序：CRITICAL 在 WARN 前面，WARN 在 INFO 前面")
    void alertsAreSortedBySeverity() {
        StubDb db = new StubDb()
                .with("hub_memory", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 AND status IN", 1)
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1", 1)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND risk_level IN", 2)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND expire_at", 1)
                .with("status = 'ERROR' AND enabled = 1", new ArrayList<>())
                .with("FROM hub_task WHERE status IN", new ArrayList<>());

        List<Alert> alerts = serviceWith(db).alerts();

        // 期望顺序：APPROVAL(WARN) → APPROVAL_EXPIRING(INFO)
        // 库里倒序插进去的意图是：无论构造顺序如何，输出都必须按级别排
        assertEquals(List.of("APPROVAL", "APPROVAL_EXPIRING"),
                alerts.stream().map(Alert::kind).toList());
        assertTrue(alerts.get(0).weight() <= alerts.get(1).weight());
    }

    @Test
    @DisplayName("每条告警都必须给下一步动作 —— 光报问题不告诉怎么办等于没报")
    void everyAlertHasHint() {
        StubDb db = new StubDb()
                .with("hub_memory", new ArrayList<>())
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1 AND status IN", 0)
                .with("SELECT COUNT(*) FROM agent_registry WHERE enabled = 1", 0)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND risk_level IN", 1)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING' AND expire_at", 1)
                .with("SELECT COUNT(*) FROM hub_approval WHERE status = 'PENDING'", 2)
                .with("status = 'ERROR' AND enabled = 1", new ArrayList<>())
                .with("FROM hub_task WHERE status IN", new ArrayList<>())
                .with("output IS NULL OR output = ''", 2)
                .with("status = 'FAILED' AND DATE(created_at) = CURDATE()", 4)
                .with("i.direction = 'IN'", 1);

        List<Alert> alerts = serviceWith(db).alerts();

        assertTrue(alerts.size() >= 4, "构造了多个问题，告警不该只有一条：" + alerts.size());
        for (Alert a : alerts) {
            assertTrue(a.hint() != null && !a.hint().isBlank(),
                    "告警 " + a.kind() + " 没有给出下一步动作");
        }
    }

    @Test
    @DisplayName("趋势图补零：7 天里只有 1 天有数据，仍要返回 7 个点")
    void dailyFillsMissingDays() {
        String today = java.time.LocalDate.now().toString();
        Map<String, Object> oneRow = new HashMap<>();
        oneRow.put("d", today);
        oneRow.put("c", 5L);
        // SQL 里同时选了 s/f 两列，桩也要给全 —— 这是桩不全，不是代码有问题。
        // 反过来，代码那边也不该假设这两列一定在（见 MonitorService.num）。
        oneRow.put("s", 4L);
        oneRow.put("f", 1L);

        StubDb db = new StubDb()
                .with("GROUP BY DATE(created_at)", new ArrayList<>(List.of(oneRow)))
                .with("hub_task GROUP BY status", new ArrayList<>())
                .with("FROM hub_task ORDER BY id DESC", new ArrayList<>());

        var stats = serviceWith(db).taskStats();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> daily = (List<Map<String, Object>>) stats.get("daily");
        assertEquals(7, daily.size(), "缺数据的日子也要占位，否则折线图会把 7 天画成 1 天");
        assertEquals(5, daily.get(6).get("count"), "最后一天应是今天");
        assertEquals(0, daily.get(0).get("count"), "最早那天没有数据应为 0");
    }

    @Test
    @DisplayName("成功率没有样本时返回 null，而不是 0% —— 0% 看起来像全挂了")
    void successRateIsNullWhenNoSamples() {
        StubDb db = new StubDb()
                .with("GROUP BY status", new ArrayList<>())
                .with("SUM(current_sessions)", 0)
                .with("SUM(max_concurrency)", 0)
                .with("SUM(success_count)", 0)
                .with("SUM(fail_count)", 0)
                .with("agent_registry ORDER BY id", new ArrayList<>());

        var stats = serviceWith(db).agentStats();

        @SuppressWarnings("unchecked")
        Map<String, Object> rate = (Map<String, Object>) stats.get("successRate");
        assertNull(rate.get("percent"), "没有执行记录时不该显示 0%");
        assertEquals(0, rate.get("success"));
    }

    @Test
    @DisplayName("成功率的百分比计算：3 成 1 败 = 75.0")
    void successRatePercent() {
        StubDb db = new StubDb()
                .with("GROUP BY status", new ArrayList<>())
                .with("SUM(current_sessions)", 0)
                .with("SUM(max_concurrency)", 0)
                .with("SUM(success_count)", 3)
                .with("SUM(fail_count)", 1)
                .with("agent_registry ORDER BY id", new ArrayList<>());

        var stats = serviceWith(db).agentStats();

        @SuppressWarnings("unchecked")
        Map<String, Object> rate = (Map<String, Object>) stats.get("successRate");
        assertEquals(75.0, rate.get("percent"));
    }

    @Test
    @DisplayName("「可调度」要把并发已满的排除掉 —— 只看状态会高估多少活还能接")
    void dispatchableExcludesFullAgents() {
        Map<String, Object> online = new HashMap<>();
        online.put("agent_key", "claude");
        online.put("display_name", "Claude Code");
        online.put("status", "ONLINE");
        online.put("current_sessions", 2);
        online.put("max_concurrency", 2);

        StubDb db = new StubDb()
                .with("GROUP BY status", new ArrayList<>())
                .with("SUM(current_sessions)", 2)
                .with("SUM(max_concurrency)", 2)
                .with("SUM(success_count)", 0)
                .with("SUM(fail_count)", 0)
                // 关键：这条 SQL 自带并发余量判断，返回 0 表示满员
                .with("AND status IN ('ONLINE','CONNECTABLE')", 0)
                .with("SELECT COUNT(*) FROM agent_registry", 1)
                .with("agent_registry ORDER BY id", new ArrayList<>(List.of(online)));

        var stats = serviceWith(db).agentStats();

        assertEquals(1, stats.get("total"));
        assertEquals(0, stats.get("dispatchable"), "两个会话位都占满了，不该算成可调度");
    }

    @Test
    @DisplayName("count() 的变长参数里不能混进类型参数 —— 那会被当成 SQL 占位符的绑定值")
    void countCallsNeverPassStrayArguments() {
        StubDb db = new StubDb().with("hub_memory", new ArrayList<>());

        // 触发所有会走 count() 的统计路径
        serviceWith(db).overview();

        List<Object[]> calls = db.queryForObjectArgs();
        assertTrue(!calls.isEmpty(), "overview 应该至少调一次 queryForObject");

        for (Object[] call : calls) {
            String sql = (String) call[0];
            assertTrue(call[1] instanceof Class<?>, "第二个参数必须是返回类型：" + sql);
            if (call.length > 2) {
                // 变长参数位上不允许出现任何绑定值。
                // 历史上这里误传过 Integer.class —— 那会被 Spring 当成 SQL 占位符的值，
                // 真实库立刻报 "Parameter index out of range (1 > number of parameters, which is 0)"，
                // 而桩库里只是静默返回，测试全绿、线上报警。
                Object extra = call[2];
                boolean empty = extra == null
                        || (extra instanceof Object[] a && a.length == 0);
                assertTrue(empty, "count() 被传了多余的绑定值，真实库会直接报错：" + sql);
            }
        }
    }

    @Test
    @DisplayName("任何一条统计挂掉都不能让 overview 整体失败")
    void overviewSurvivesPartialFailure() {
        StubDb db = new StubDb()
                .with("hub_memory", new RuntimeException("connection reset"))
                .with("agent_registry", new RuntimeException("lock wait timeout"));

        assertDoesNotThrow(() -> serviceWith(db).overview());
    }
}
