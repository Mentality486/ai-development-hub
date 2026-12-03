package com.aihub.web.usage;

import com.aihub.common.R;
import com.aihub.system.llm.LlmUsageRecorder;
import com.aihub.system.llm.LlmUsageService;
import com.aihub.web.security.WhoAmI;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 大模型用量与上下文占用。
 *
 * <p>和 {@code /api/monitor} 分开：那个是"系统现在活得好不好"（在线 Agent、排队任务），
 * 这个是"钱和上下文花在哪了"。放在一起会让监控页变成一个什么都有的杂货铺，
 * 而这两块的使用场景根本不同 —— 前者是运维看，后者是自己看自己花了多少。
 */
@RestController
@RequestMapping("/api/usage")
public class UsageController {

    private final LlmUsageService usageService;
    private final LlmUsageRecorder recorder;

    public UsageController(LlmUsageService usageService, LlmUsageRecorder recorder) {
        this.usageService = usageService;
        this.recorder = recorder;
    }

    /**
     * 看板总览。
     *
     * @param days 最近多少天，默认 7；传 0 表示全部时间
     */
    @GetMapping
    public R<Map<String, Object>> overview(@RequestParam(value = "days", required = false) Integer days) {
        return R.ok(usageService.overview(days == null ? 7 : days));
    }

    /** 最近若干次调用明细，用于排查"这笔 token 花在哪了"。 */
    @GetMapping("/recent")
    public R<java.util.List<Map<String, Object>>> recent(
            @RequestParam(value = "limit", required = false, defaultValue = "30") int limit) {
        return R.ok(recorder.recent(limit));
    }

    /**
     * 某段对话当前的上下文占用。
     *
     * <p>前端传的是它自己的 sessionKey（页面里那个），这里补上用户前缀 ——
     * 与 {@code /api/chat/stream} 里 {@code "web:" + userId + ":" + sessionKey} 的规则一致。
     * 不补的话永远查不到，页面上会一直显示"未知"。
     */
    @GetMapping("/session")
    public R<Map<String, Object>> session(@RequestParam("sessionKey") String sessionKey) {
        Long userId = WhoAmI.userId();
        String scoped = userId == null || sessionKey.startsWith("web:")
                ? sessionKey
                : "web:" + userId + ":" + sessionKey;
        Map<String, Object> m = new LinkedHashMap<>(recorder.sessionContext(scoped));
        m.put("scopedKey", scoped);
        return R.ok(m);
    }
}
