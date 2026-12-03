package com.aihub.system.audit;

import com.aihub.common.SettingKeys;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.system.setting.SettingService;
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
 * <p>保留期优先读「系统配置」页的 {@code system.audit.retention-days}，读不到才退回
 * 配置文件里的 {@code hub.audit.retention-days}（180 天）。每天凌晨 3:20 跑一次 ——
 * 避开业务高峰，且分钟数错开整点，免得和别的定时任务撞在一起。
 *
 * <p><b>保留期在每次清理时现读，不在构造器里缓存</b>：这个任务是每天才跑一次的，
 * 现读一次的成本可以忽略，但改了配置还要等服务重启才生效，页面上写的「立即生效」
 * 就成了假话。而它是"会删数据"的任务，用户改小保留期后等一天才发现没按新值删，
 * 会以为系统坏了。
 */
@Component
public class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

    private static final int FALLBACK_DAYS = 180;

    private final AuditService auditService;
    private final SettingService settingService;
    private final int configuredDays;

    public AuditRetentionJob(AuditService auditService,
                             SettingService settingService,
                             @Value("${hub.audit.retention-days:180}") int configuredDays) {
        this.auditService = auditService;
        this.settingService = settingService;
        this.configuredDays = configuredDays;
        if (configuredDays < 1) {
            log.warn("审计保留天数配置为 {}，按 {} 天处理（不允许无限保留或立即删除）",
                    configuredDays, FALLBACK_DAYS);
        }
    }

    @Scheduled(cron = "${hub.audit.purge-cron:0 20 3 * * ?}")
    public void purge() {
        int days = retentionDays();
        try {
            int removed = auditService.purge(days);
            if (removed > 0) {
                // 清理本身也是系统动作，记一笔 —— 否则"某天日志突然少了一段"没人解释得清
                auditService.system(AuditLog.ACTION_DELETE, AuditLog.TARGET_RUNTIME, "audit-log",
                        "清理 " + days + " 天前的审计日志，共 " + removed + " 条");
            }
        } catch (RuntimeException e) {
            log.error("审计日志清理失败（不影响业务）", e);
        }
    }

    /** 当前生效的保留天数。页面改了就按新值算，不用等重启。 */
    public int retentionDays() {
        int days = configuredDays < 1 ? FALLBACK_DAYS : configuredDays;
        if (settingService != null) {
            days = settingService.intValue(SettingKeys.AUDIT_RETENTION_DAYS, days);
        }
        // 再兜一次：设置项允许 30~3650，但表里可能被人手工改坏
        return days < 1 ? FALLBACK_DAYS : days;
    }
}
