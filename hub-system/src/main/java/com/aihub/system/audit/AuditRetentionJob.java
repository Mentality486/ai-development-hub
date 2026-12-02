package com.aihub.system.audit;

import com.aihub.system.audit.entity.AuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 审计日志的保留期清理。
 *
 * <p><b>为什么审计日志也要删</b>：这张表每次 API 调用都会写一行，一年下来是百万级。
 * 不清理的话查询会越来越慢，最后为了能查得动只能手工 truncate —— 那才是真丢审计。
 * 按保留期滚动的清理既保住了回溯能力，也不让表无限膨胀。
 *
 * <p>默认保留 {@code hub.audit.retention-days}（180 天）。每天凌晨 3:20 跑一次 ——
 * 避开业务高峰，且分钟数错开整点，免得和别的定时任务撞在一起。
 */
@Component
public class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

    private final AuditService auditService;
    private final int retentionDays;

    public AuditRetentionJob(AuditService auditService,
                             @Value("${hub.audit.retention-days:180}") int retentionDays) {
        this.auditService = auditService;
        this.retentionDays = retentionDays;
        if (retentionDays < 1) {
            log.warn("审计保留天数配置为 {}，按 180 天处理（不允许无限保留或立即删除）", retentionDays);
        }
    }

    @Scheduled(cron = "${hub.audit.purge-cron:0 20 3 * * ?}")
    public void purge() {
        try {
            int removed = auditService.purge(retentionDays);
            if (removed > 0) {
                // 清理本身也是系统动作，记一笔 —— 否则"某天日志突然少了一段"没人解释得清
                auditService.system(AuditLog.ACTION_DELETE, AuditLog.TARGET_RUNTIME, "audit-log",
                        "清理 " + retentionDays + " 天前的审计日志，共 " + removed + " 条");
            }
        } catch (RuntimeException e) {
            log.error("审计日志清理失败（不影响业务）", e);
        }
    }
}
