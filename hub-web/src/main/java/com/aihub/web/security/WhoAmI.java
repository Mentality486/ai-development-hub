package com.aihub.web.security;

import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 取「当前登录的是谁」。
 *
 * <p>为什么单独一个类：这个动作在六个控制器里各写了一遍
 * （{@code PermissionInterceptor}、{@code AuditService}、{@code ApprovalController}、
 * {@code TaskController}、{@code SettingController}、{@code UserController}），
 * 每处的判空与类型判断都略有差别。一人一个 AI 总管之后，"当前用户"从
 * 审计信息变成了<b>业务主键</b>（决定用谁的人格、谁的记忆、谁的模型），
 * 再各写一遍迟早会有一处写错 —— 而写错的后果是"看到别人的小明"，不会报错。
 */
public final class WhoAmI {

    private WhoAmI() {
    }

    /** 当前登录用户，未登录返回 null。 */
    public static LoginUser get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return null;
        }
        return auth.getPrincipal() instanceof LoginUser u ? u : null;
    }

    /**
     * 当前登录用户 id，未登录返回 null。
     *
     * <p>刻意返回 null 而不是抛异常：调用方里有 {@code /v1/chat/completions}
     * 这种走共享口令、没有 JWT 的入口，那里本来就该退回系统兜底身份。
     * 需要"必须登录"的地方自己判空并抛错，语义更清楚。
     */
    public static Long userId() {
        LoginUser u = get();
        return u == null ? null : u.id();
    }

    /** 当前登录用户名，未登录返回 null。只用于展示，不要拿来做业务判断。 */
    public static String username() {
        LoginUser u = get();
        return u == null ? null : u.username();
    }
}
