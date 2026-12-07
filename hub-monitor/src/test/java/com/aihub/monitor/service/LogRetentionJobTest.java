package com.aihub.monitor.service;

import com.aihub.common.AuditSink;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 日志保留期清理的行为测试。
 *
 * <p><b>为什么不测 SQL 文本长什么样</b>：断言 "SQL 里包含 DELETE FROM" 只能
 * 证明代码没被改动。这里测的是四件真正会出事的事：
 * <ol>
 *   <li><b>0 或负数不能等于"删除全部"</b> —— 设置页输错一个数字就清空排查依据，
 *       而且不可撤销；</li>
 *   <li><b>只删已结束的对话</b> —— 进行中的对话被拦腰砍断，
 *       用户翻记录时会突然少一段；</li>
 *   <li><b>分批有上限</b> —— 一次删几百万行会长时间锁表，
 *       期间任务详情页打不开；</li>
 *   <li><b>一张表失败不连累另外两张</b> —— 日志清理是"能清多少算多少"的活。</li>
 * </ol>
 */
class LogRetentionJobTest {

    /** 记录每条 SQL 与入参，并按预设的每批条数返回。 */
    private static final class FakeDb {
        private final List<String> sqls = new ArrayList<>();
        private final List<Object[]> args = new ArrayList<>();
        /** 每批返回几条；默认 0（表示已经删完）。 */
        private int perBatch = 0;
        /** 命中这个片段时抛异常，用来模拟某张表坏掉。 */
        private String failOn;
        private int failAfterCalls = Integer.MAX_VALUE;

        JdbcTemplate build() {
            return mock(JdbcTemplate.class, inv -> {
                String sql = (String) inv.getArgument(0);
                sqls.add(sql);
                args.add(inv.getArguments());
                if (failOn != null && sql.contains(failOn) && sqls.size() > failAfterCalls) {
                    throw new org.springframework.jdbc.BadSqlGrammarException(
                            null, sql, new java.sql.SQLException("boom"));
                }
                if ("update".equals(inv.getMethod().getName())) {
                    return perBatch;
                }
                return null;
            });
        }

        long countMatching(String fragment) {
            return sqls.stream().filter(s -> s.contains(fragment)).count();
        }
    }

    private static ObjectProvider<SettingReader> reader(int days) {
        SettingReader r = new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return days;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return fallback;
            }
        };
        return new ObjectProvider<>() {
            @Override
            public SettingReader getObject(Object... args) {
                return r;
            }

            @Override
            public SettingReader getIfAvailable() {
                return r;
            }

            @Override
            public SettingReader getIfUnique() {
                return r;
            }

            @Override
            public SettingReader getObject() {
                return r;
            }
        };
    }

    private static ObjectProvider<SettingReader> noReader() {
        return new ObjectProvider<>() {
            @Override
            public SettingReader getObject(Object... args) {
                throw new IllegalStateException("no bean");
            }

            @Override
            public SettingReader getIfAvailable() {
                return null;
            }

            @Override
            public SettingReader getIfUnique() {
                return null;
            }

            @Override
            public SettingReader getObject() {
                throw new IllegalStateException("no bean");
            }
        };
    }

    private static ObjectProvider<AuditSink> sink(AuditSink s) {
        return new ObjectProvider<>() {
            @Override
            public AuditSink getObject(Object... args) {
                return s;
            }

            @Override
            public AuditSink getIfAvailable() {
                return s;
            }

            @Override
            public AuditSink getIfUnique() {
                return s;
            }

            @Override
            public AuditSink getObject() {
                return s;
            }
        };
    }

    private static LogRetentionJob job(FakeDb db, ObjectProvider<SettingReader> reader,
                                       ObjectProvider<AuditSink> sink) {
        return new LogRetentionJob(db.build(), reader, sink);
    }

    @Test
    @DisplayName("没有设置读取器时用默认值，而不是当成 0 天")
    void defaultsWhenNoSettingReader() {
        LogRetentionJob j = job(new FakeDb(), noReader(), sink(AuditSink.NONE));

        assertEquals(30, j.retentionDays(SettingKeys.RUN_LOG_RETENTION_DAYS, 30));
        assertEquals(180, j.retentionDays(SettingKeys.TASK_LOG_RETENTION_DAYS, 180));
    }

    @Test
    @DisplayName("设置成 0 或负数要退回默认值 —— 否则等于「删除全部日志」，手滑一次就不可撤销")
    void nonPositiveFallsBackToDefault() {
        LogRetentionJob zero = job(new FakeDb(), reader(0), sink(AuditSink.NONE));
        assertEquals(30, zero.retentionDays(SettingKeys.RUN_LOG_RETENTION_DAYS, 30));

        LogRetentionJob negative = job(new FakeDb(), reader(-7), sink(AuditSink.NONE));
        assertEquals(30, negative.retentionDays(SettingKeys.RUN_LOG_RETENTION_DAYS, 30));

        // 1 天是合法值：想少留就填 1，不能把它也当成非法
        LogRetentionJob one = job(new FakeDb(), reader(1), sink(AuditSink.NONE));
        assertEquals(1, one.retentionDays(SettingKeys.RUN_LOG_RETENTION_DAYS, 30));
    }

    @Test
    @DisplayName("对话消息只删已结束的对话 —— 进行中的对话开了很久也不动")
    void conversationPruneOnlyTouchesClosedConversations() {
        FakeDb db = new FakeDb();
        job(db, reader(365), sink(AuditSink.NONE)).prune();

        String convSql = db.sqls.stream()
                .filter(s -> s.contains("hub_conversation_message"))
                .findFirst().orElseThrow();
        assertTrue(convSql.contains("status = 'CLOSED'"),
                "删对话消息必须限定在已结束的对话上，否则会砍断正在聊的上下文。\nSQL: " + convSql);

        // 三张表各删一次（每张 returns 0，一次就停）
        assertEquals(1, db.countMatching("FROM agent_run_log"));
        assertEquals(1, db.countMatching("FROM hub_task_log"));
        assertEquals(1, db.countMatching("FROM hub_conversation_message"));
    }

    @Test
    @DisplayName("每批删不满就停，不空跑第二趟")
    void stopsWhenBatchNotFull() {
        FakeDb db = new FakeDb();
        db.perBatch = 10;
        Map<String, Integer> removed = job(db, reader(30), sink(AuditSink.NONE)).prune();

        assertEquals(10, removed.get("runLog"));
        assertEquals(3, db.sqls.size(), "三张表各删一趟就够，不该再空跑");
    }

    @Test
    @DisplayName("删满一批就继续删，但有轮数上限 —— 一次删几百万行会长时间锁表")
    void batchesUntilCap() {
        FakeDb db = new FakeDb();
        db.perBatch = LogRetentionJob.BATCH;
        Map<String, Integer> removed = job(db, reader(30), sink(AuditSink.NONE)).prune();

        // 每张表 20 轮 × 1000 条
        assertEquals(20 * LogRetentionJob.BATCH, removed.get("runLog"));
        assertEquals(60, db.sqls.size());
    }

    @Test
    @DisplayName("一张表坏掉，另外两张照清 —— 不能因为索引缺失就全都不清")
    void oneTableFailingDoesNotBlockOthers() {
        FakeDb db = new FakeDb();
        db.perBatch = 5;
        db.failOn = "FROM agent_run_log";
        db.failAfterCalls = 0; // 第一次命中就抛

        Map<String, Integer> removed = job(db, reader(30), sink(AuditSink.NONE)).prune();

        assertEquals(0, removed.get("runLog"), "坏掉的那张报 0");
        assertEquals(5, removed.get("taskLog"), "另外两张照常清");
        assertEquals(5, removed.get("conversation"));
    }

    @Test
    @DisplayName("真删了东西才记审计 —— 每天记一条「清理了 0 条」等于把审计日志也变成噪声")
    void auditOnlyWhenSomethingWasRemoved() {
        AuditSink s = mock(AuditSink.class);
        when(s.available()).thenReturn(true);

        FakeDb idle = new FakeDb();
        job(idle, reader(30), sink(s)).prune();
        verify(s, never()).ok(anyString(), anyString(), anyString(), anyString(), anyString());

        FakeDb busy = new FakeDb();
        busy.perBatch = 3;
        job(busy, reader(30), sink(s)).prune();
        verify(s).ok(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("审计写入失败不能把清理结果也丢掉")
    void auditFailureIsSwallowed() {
        AuditSink broken = mock(AuditSink.class);
        when(broken.available()).thenReturn(true);
        org.mockito.Mockito.doThrow(new RuntimeException("audit down"))
                .when(broken).ok(any(), any(), any(), any(), any());

        FakeDb db = new FakeDb();
        db.perBatch = 4;
        Map<String, Integer> removed = job(db, reader(30), sink(broken)).prune();

        assertEquals(4, removed.get("runLog"));
    }

    @Test
    @DisplayName("数据库整个挂掉时 purge() 也不往外抛 —— 定时任务抛一次就被 Spring 永久停掉")
    void scheduledEntrySwallowsExceptions() {
        // 用 answer 而不是 when(...)：JdbcTemplate.update 是可变参方法，
        // 桩写的 any(Object[].class) 匹配不上真实调用 update(sql, 单个参数)，
        // 于是桩没生效、mock 默认返回 0，purge() 从头到尾没碰到异常 ——
        // 这条用例曾经因此变成假守卫。
        JdbcTemplate exploding = mock(JdbcTemplate.class, inv -> {
            throw new RuntimeException("db gone");
        });
        LogRetentionJob j = new LogRetentionJob(exploding, noReader(), sink(AuditSink.NONE));

        // 不抛就是通过。
        //
        // 说明这条用例钉的是「库挂了 purge() 全程不抛」这个整体性质，
        // 它由每张表各自的 pruneSafely 兜住（见 oneTableFailingDoesNotBlockOthers）；
        // purge() 外层那个 try/catch 目前走不到 —— 它是给以后往 purge() 里加代码留的保险，
        // 不是今天有代码路径会触发的东西。不装作它被这条用例覆盖了。
        j.purge();
    }

    @Test
    @DisplayName("两张表的 SQL 各自独立 —— 任务日志不能因为和对话消息共用一条语句而被连带删掉")
    void eachTableUsesItsOwnStatement() {
        FakeDb db = new FakeDb();
        job(db, reader(30), sink(AuditSink.NONE)).prune();

        assertFalse(db.sqls.stream().anyMatch(s -> s.contains("agent_run_log")
                && s.contains("hub_task_log")), "不该有一条语句同时删两张表");
    }
}
