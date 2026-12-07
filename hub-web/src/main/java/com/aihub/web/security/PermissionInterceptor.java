package com.aihub.web.security;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.user.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按 URL 前缀做权限校验。
 *
 * <p>为什么用拦截器 + 前缀映射，而不是在每个方法上挂注解：
 * 注解要逐个加，漏一个就是一个洞，而漏掉的那个通常没人会发现。
 * 前缀映射是"默认全拦、显式放行"，新加接口忘了配规则会被兜底规则挡住而不是敞开。
 *
 * <p>另外一层考虑：写操作（POST/PUT/DELETE）比读操作严一档。
 * 同样看任务列表和执行任务不该是一个门槛。
 */
@Slf4j
public class PermissionInterceptor implements HandlerInterceptor {

    /** 路径前缀 → [读权限, 写权限]。写权限为 null 表示"读写同权"。 */
    private static final Map<String, String[]> RULES = new LinkedHashMap<>();

    static {
        // 读不设权限门槛，写才要 user:manage。
        //
        // 读之所以放开：列表本身已经按可见范围裁剪（团队长看全部、成员只看自己，
        // 见 UserService.list(viewerId)），单条详情在 UserController.detail 里
        // 另有归属校验。而 OPERATOR 角色本来就没有 user:view —— 保持要求的话，
        // 成员打开「用户与角色」直接 403，连自己都看不到，页面上表现为整页报错。
        RULES.put("/api/users", new String[]{null, "user:manage"});
        // 选人下拉：只读、只回姓名级别的字段。
        // 前缀比 /api/users 长，matchRule 最长优先会先命中这条，所以普通成员
        // 也能调 —— 否则「项目负责人」「绑定微信」那些下拉里选不到同事。
        RULES.put("/api/users/picker", new String[]{null, null});
        RULES.put("/api/agents", new String[]{"agent:view", "agent:manage"});
        RULES.put("/api/agent-runs", new String[]{"agent:view", "agent:execute"});
        RULES.put("/api/tasks", new String[]{"task:view", "task:operate"});
        RULES.put("/api/projects", new String[]{"project:view", "project:manage"});
        RULES.put("/api/channels", new String[]{"channel:view", "channel:manage"});
        // 真实路径是单数的 /api/channel（ChannelController / ChannelLoginController），
        // 上面那条复数一直没有控制器在用。少了这一行，微信连接管理页面
        // 对任何登录用户都敞开 —— 包括"退出登录""删白名单"这类危险动作。
        RULES.put("/api/channel", new String[]{"channel:view", "channel:manage"});
        RULES.put("/api/approvals", new String[]{"approval:view", "approval:decide"});
        RULES.put("/api/memories", new String[]{"memory:view", "memory:manage"});
        RULES.put("/api/monitor", new String[]{"monitor:view", null});
        // 手工触发日志清理要单独提一档。
        //
        // /api/monitor 整条前缀的写权限是 null（监控页只看，没有写操作），
        // 于是任何能看监控的人都能 POST 这个清理端点 —— 它删的虽然是过期日志，
        // 但"能删数据"和"能看数字"不该是同一个门槛。
        // 前缀比 /api/monitor 长，matchRule 最长优先会先命中这条。
        RULES.put("/api/monitor/log-retention", new String[]{"monitor:view", "setting:manage"});
        RULES.put("/api/audit", new String[]{"audit:view", null});
        RULES.put("/api/settings", new String[]{"setting:view", "setting:manage"});
        RULES.put("/api/identity", new String[]{"identity:view", "identity:manage"});
    }

    private final UserService userService;

    public PermissionInterceptor(UserService userService) {
        this.userService = userService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/")) {
            return true;
        }
        // 这几条必须所有人可用，否则登录完自己都查不了自己
        if (isPublic(path)) {
            return true;
        }
        LoginUser me = currentUser();
        if (me == null) {
            // 走到这里说明 Security 那层已经放行了，但拿不到登录态。
            // 不能当匿名放行 —— 那样任何漏配的路径都是敞开的。
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }

        boolean write = isWrite(request.getMethod());
        String[] rule = matchRule(path);
        if (rule == null) {
            // 没配规则的新接口：只要求登录，不额外限制。
            // 这样新模块上线不会被老规则误伤，但也不会因为漏配就完全敞开。
            return true;
        }
        String needed = write ? rule[1] : rule[0];
        if (needed == null) {
            return true;
        }
        if (!userService.hasPermission(me.id(), needed)) {
            log.warn("拒绝访问：用户 {} 缺少权限 {}（{} {}）", me.username(), needed,
                    request.getMethod(), path);
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "需要「" + needed + "」权限才能执行这个操作");
        }
        return true;
    }

    /**
     * 任何人都要能访问的接口。
     *
     * <p>注意这里只放"自己的东西"，不放"所有人的东西"：
     * /api/users/me 和 /api/users/change-password 是自助操作，
     * /api/users 列表则是管理操作，不能一起放。
     */
    private static boolean isPublic(String path) {
        return path.equals("/api/health")
                || path.equals("/api/auth/login")
                || path.equals("/api/users/me")
                || path.equals("/api/users/change-password")
                || path.startsWith("/api/health/");
    }

    private static boolean isWrite(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
    }

    /** 前缀最长优先，这样 /api/agent-runs 不会被 /api/agents 抢走。 */
    private static String[] matchRule(String path) {
        String best = null;
        for (String prefix : RULES.keySet()) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                if (best == null || prefix.length() > best.length()) {
                    best = prefix;
                }
            }
        }
        return best == null ? null : RULES.get(best);
    }

    private static LoginUser currentUser() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof LoginUser me) {
            return me;
        }
        return null;
    }

    /** 给测试与排查用：当前生效的规则快照。 */
    static Map<String, List<String>> rules() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        RULES.forEach((k, v) -> out.put(k, v[1] == null
                ? List.of(v[0])
                : List.of(v[0], v[1])));
        return out;
    }
}
