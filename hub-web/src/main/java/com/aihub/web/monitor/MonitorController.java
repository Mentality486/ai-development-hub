package com.aihub.web.monitor;

import com.aihub.common.R;
import com.aihub.monitor.service.MonitorService;
import com.aihub.monitor.vo.Alert;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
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

    public MonitorController(MonitorService monitorService) {
        this.monitorService = monitorService;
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
}
