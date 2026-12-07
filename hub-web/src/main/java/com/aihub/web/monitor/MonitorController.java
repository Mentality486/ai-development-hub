package com.aihub.web.monitor;

import com.aihub.common.R;
import com.aihub.monitor.service.LogRetentionJob;
import com.aihub.monitor.service.MonitorService;
import com.aihub.monitor.service.StartupSelfCheck;
import com.aihub.monitor.vo.Alert;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统监控接口（需求"模块十 Web 后台"首页 + 需求 6.5 "系统监控"）。
 *
 * <p>需求里明写了三个接口 {@code /api/monitor/overview|agents|tasks}，
 * 这里照做，另外补了 approvals / channels / memory 三个 —— 首页要展示的
 * 审批待办、微信连接状态、记忆条数都需要，分成三个接口会让首页发六次请求。
 */
@RestController
@RequestMapping("/api/monitor")
public class MonitorController {

    private final MonitorService monitorService;
    private final StartupSelfCheck selfCheck;
    private final LogRetentionJob logRetentionJob;

    public MonitorController(MonitorService monitorService, StartupSelfCheck selfCheck,
                             LogRetentionJob logRetentionJob) {
        this.monitorService = monitorService;
        this.selfCheck = selfCheck;
        this.logRetentionJob = logRetentionJob;
    }

    /**
     * 启动自检：把"现在能不能干活"一次性说清楚。
     *
     * <p>WSL 重启、Windows 重启、MySQL 容器没起来这些情况下，服务照样能启动、健康检查照样 200，
     * 但一个任务也跑不了。这个接口就是用来在第一时间把那种状态暴露出来的。
     */
    @GetMapping("/self-check")
    public R<Map<String, Object>> selfCheck() {
        return R.ok(selfCheck.asMap(selfCheck.run()));
    }

    /** 首页总览：一次拿全，前端只发一个请求。 */
    @GetMapping("/overview")
    public R<Map<String, Object>> overview() {
        return R.ok(monitorService.overview());
    }

    @GetMapping("/agents")
    public R<Map<String, Object>> agents() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", monitorService.agentStats());
        m.put("rows", monitorService.agentRows());
        return R.ok(m);
    }

    @GetMapping("/tasks")
    public R<Map<String, Object>> tasks(@RequestParam(required = false) String status,
                                        @RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", monitorService.taskStats());
        m.put("rows", monitorService.taskRows(status, limit));
        return R.ok(m);
    }

    /** 只取告警。首页顶部横幅轮询用这个，比整个 overview 轻。 */
    @GetMapping("/alerts")
    public R<List<Alert>> alerts() {
        return R.ok(monitorService.alerts());
    }

    /**
     * 手工触发一次日志保留期清理。
     *
     * <p>为什么要这个入口：清理挂在每天凌晨 03:40，而验证一段"每天三点半才跑"
     * 的代码只能等到第二天 —— 这种代码基本等于没被验证过。
     * 有了这个端点就能当场跑、当场看删了多少条。
     *
     * <p>只删超过保留期的数据，跑几次结果一样，所以不做幂等保护；
     * 但它删的是日志，权限上仍归在管理端（登录 + 管理员）。
     */
    @PostMapping("/log-retention/prune")
    public R<Map<String, Integer>> pruneLogs() {
        return R.ok(logRetentionJob.prune());
    }
}
