package com.aihub.monitor.service;

import com.aihub.common.AuditSink;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日志保留期清理。
 *
 * <p><b>修的是什么</b>（体检报告 P2-2）：三张日志表
 * （{@code agent_run_log} / {@code hub_task_log} / {@code hub_conversation_message}）
 * 从来没有清理，只有 {@code hub_audit_log} 有 {@code AuditRetentionJob}。
 * 实测 {@code agent_run_log} 四天涨了 3527 行，按这个速率一年四十几万行。
 *
 * <p>它不会在某天突然报错，只会让「打开任务详情」慢慢变慢 ——
 * 而那时已经没人记得是谁在什么时候往这张表里写了什么。
 *
 * <p><b>为什么三张表用三个设置项</b>：它们的重要程度根本不同。
 * {@code agent_run_log} 是 Agent 的原始输出，结论已经落在任务表和交付物表里，
 * 这里留的是过程，30 天够复盘；{@code hub_task_log} 是给用户看的推进过程，
 * 任务详情页直接读它，留 180 天；对话消息最私人，留 365 天。
 * 共用一个数字必然按最短的那个走，等于把两份更有用的数据也一起削掉。
 *
 * <p><b>为什么用 JdbcTemplate 而不是各模块的 Mapper</b>：与
 * {@link MonitorService} 同一个理由 —— 三张表分属三个模块，
 * 逐个注入会让 hub-monitor 依赖全部业务模块。这里只做一条 DELETE，
 * 写在手边比绕一圈更清楚。
 *
 * <p><b>为什么不一次删完</b>：一次删几百万行会长时间锁表，
 * 期间用户点任务详情会卡住。所以分批、每批 {@link #BATCH} 条、
 * 每轮最多 {@link #MAX_ROUNDS} 批，删不完下一天接着删。
 */
@Component
public class LogRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(LogRetentionJob.class);

    /** 一批删多少。与审计清理保持一致：小到不会长时间锁表，大到不至于一天只清掉一点点。 */
    static final int BATCH = 1000;

    /**
     * 一轮最多删几批。
     *
     * <p>积压很多时不要把一次清理拖成十几分钟 —— 那会让「清理」本身变成
     * 一个需要留意的事件。删不完就明天继续，反正每天都在删。
     */
    static final int MAX_ROUNDS = 20;

    private static final int FALLBACK_RUN_DAYS = 30;
    private static final int FALLBACK_TASK_DAYS = 180;
    private static final int FALLBACK_CONVERSATION_DAYS = 365;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<SettingReader> settingReaderProvider;
    private final ObjectProvider<AuditSink> auditSinkProvider;

    public LogRetentionJob(JdbcTemplate jdbc,
                           ObjectProvider<SettingReader> settingReaderProvider,
                           ObjectProvider<AuditSink> auditSinkProvider) {
        this.jdbc = jdbc;
        this.settingReaderProvider = settingReaderProvider;
        this.auditSinkProvider = auditSinkProvider;
    }

    /**
     * 定时清理。
     *
     * <p>cron 刻意错开审计清理的 03:20：两条都在删表，撞在一起只是让
     * 那一分钟更难解释。03:40 是同一个凌晨窗口里离它最远的整点。
     */
    @Scheduled(cron = "${hub.log.purge-cron:0 40 3 * * ?}")
    public void purge() {
        try {
            Map<String, Integer> removed = prune();
            int total = removed.values().stream().mapToInt(Integer::intValue).sum();
            if (total > 0) {
                log.info("日志清理完成：{}", removed);
            }
        } catch (RuntimeException e) {
            // 定时任务抛出去的异常会被 Spring 直接停掉这个任务，
            // 之后再也不会执行 —— 清理失败是次要问题，任务消失是主要问题。
            log.error("日志清理失败（下一轮重试）", e);
        }
    }

    /**
     * 跑一轮清理，返回每张表删掉的条数。
     *
     * <p>暴露成 public 是为了能手工触发一次（{@code POST /api/monitor/log-retention/prune}）——
     * 否则要验证这段代码只能等到凌晨三点四十。
     *
     * <p><b>三张表各自 try/catch</b>：一张表因为索引缺失或权限问题失败，
     * 不能让另外两张也不清。日志清理是「能清多少算多少」的活。
     */
    public Map<String, Integer> prune() {
        Map<String, Integer> removed = new LinkedHashMap<>();
        removed.put("runLog", pruneSafely("执行日志",
                retentionDays(SettingKeys.RUN_LOG_RETENTION_DAYS, FALLBACK_RUN_DAYS),
                this::pruneRunLog));
        removed.put("taskLog", pruneSafely("任务日志",
                retentionDays(SettingKeys.TASK_LOG_RETENTION_DAYS, FALLBACK_TASK_DAYS),
                this::pruneTaskLog));
        removed.put("conversation", pruneSafely("对话消息",
                retentionDays(SettingKeys.CONVERSATION_RETENTION_DAYS, FALLBACK_CONVERSATION_DAYS),
                this::pruneConversation));

        int total = removed.values().stream().mapToInt(Integer::intValue).sum();
        if (total > 0) {
            recordAudit(removed, total);
        }
        return removed;
    }

    /**
     * 读保留天数。
     *
     * <p>每次现读而不是启动时读一次：设置页写着「立即生效」，
     * 而它在构造器里读的话要重启，那就是假话。
     *
     * <p>小于 1 一律退回默认值。0 或负数如果照字面执行，
     * 等于「删除全部日志」—— 一个手滑输错就把排查依据清空了，
     * 而这种事无法撤销。想少留就填 1。
     */
    int retentionDays(String key, int fallback) {
        SettingReader reader = settingReaderProvider == null
                ? null : settingReaderProvider.getIfAvailable();
        int days = reader == null ? fallback : reader.intValue(key, fallback);
        return days < 1 ? fallback : days;
    }

    private int pruneSafely(String label, int days, java.util.function.IntFunction<Integer> task) {
        try {
            int n = task.apply(days);
            if (n > 0) {
                log.info("清理 {} 天前的{}：{} 条", days, label, n);
            }
            return n;
        } catch (RuntimeException e) {
            log.warn("清理{}失败（其它表继续）：{}", label, e.getMessage());
            return 0;
        }
    }

    /** {@code agent_run_log}：按时间删，与 run 是否还在无关 —— run 本身的记录留在 agent_run 里。 */
    int pruneRunLog(int days) {
        return batchDelete("DELETE FROM agent_run_log WHERE created_at < ? LIMIT "
                + BATCH, LocalDateTime.now().minusDays(days));
    }

    /** {@code hub_task_log}：任务详情页读它，但同样是按时间删。 */
    int pruneTaskLog(int days) {
        return batchDelete("DELETE FROM hub_task_log WHERE created_at < ? LIMIT "
                + BATCH, LocalDateTime.now().minusDays(days));
    }

    /**
     * {@code hub_conversation_message}：<b>只删已经结束的对话</b>。
     *
     * <p>这是三张表里唯一需要额外条件的。进行中的对话可能开了很久
     * （一个人的长期会话就是一条 ACTIVE 记录），按时间直接删会把
     * 他正在聊的上下文拦腰砍断；用户翻记录时突然少一段，
     * 比多占几 MB 磁盘糟得多。
     *
     * <p>子查询查的是 {@code hub_conversation}，不是本表，
     * 所以不触发 MySQL 的「不能在子查询里引用要删的表」限制，
     * 也就可以保留 {@code LIMIT} 做分批。
     */
    int pruneConversation(int days) {
        return batchDelete("DELETE FROM hub_conversation_message WHERE created_at < ?"
                + " AND conversation_id IN (SELECT id FROM hub_conversation WHERE status = 'CLOSED')"
                + " LIMIT " + BATCH, LocalDateTime.now().minusDays(days));
    }

    /**
     * 分批删，直到某一批没删满（说明删完了）或到达轮数上限。
     *
     * <p>判据是「这一批没删满」而不是「删到 0 为止」：没删满说明
     * 符合条件的数据已经不够一批了，再删一次只会白跑一趟查询。
     */
    private int batchDelete(String sql, LocalDateTime before) {
        int total = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            int n = jdbc.update(sql, before);
            total += n;
            if (n < BATCH) {
                break;
            }
        }
        return total;
    }

    /**
     * 清理动作本身要留痕。
     *
     * <p>不做这件事，某天用户发现「三个月前的任务日志不见了」时，
     * 没有任何地方能解释那是清理还是丢失 —— 而这两件事的处置方式完全不同。
     */
    private void recordAudit(Map<String, Integer> removed, int total) {
        try {
            AuditSink sink = auditSinkProvider == null ? null : auditSinkProvider.getIfAvailable();
            if (sink == null || !sink.available()) {
                return;
            }
            sink.ok(AuditSink.ACTION_DELETE, AuditSink.TARGET_RUNTIME, "log-retention",
                    "按保留期清理了 " + total + " 条日志",
                    "执行日志 " + removed.get("runLog") + " 条、任务日志 " + removed.get("taskLog")
                            + " 条、对话消息 " + removed.get("conversation") + " 条");
        } catch (RuntimeException e) {
            log.debug("记录日志清理审计失败：{}", e.getMessage());
        }
    }
}
