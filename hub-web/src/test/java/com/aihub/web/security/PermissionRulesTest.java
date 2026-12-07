package com.aihub.web.security;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.user.UserService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 权限拦截器的规则表测试。
 *
 * <p><b>为什么这个类值得单独测</b>：它是"默认全拦、显式放行"的那一层，
 * 一个前缀写错就是一个洞，而洞不会报错、不会有日志、不会有人发现。
 * 体检报告里已经出过一次同类的 —— 渠道管理的真实路径是单数
 * {@code /api/channel}，规则表里写的却是复数，于是"退出登录""删白名单"
 * 这类动作对所有登录用户敞开。
 *
 * <p>这里钉的是规则表本身的两件事：
 * <ol>
 *   <li><b>写操作的门槛必须比读操作高一档</b> —— 看数字和删数据不该同一个门槛；</li>
 *   <li><b>前缀匹配是"最长优先"</b> —— 新加的细规则不能被粗规则抢走，
 *       否则加了一条等于没加。</li>
 * </ol>
 */
class PermissionRulesTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static PermissionInterceptor interceptor(UserService userService) {
        return new PermissionInterceptor(userService);
    }

    private static void loginAs(long id, String name) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new LoginUser(id, name), null, List.of()));
    }

    private static MockHttpServletRequest req(String method, String path) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, path);
        r.setRequestURI(path);
        return r;
    }

    private static boolean pass(PermissionInterceptor it, String method, String path) {
        return it.preHandle(req(method, path), new MockHttpServletResponse(), new Object());
    }

    @Test
    @DisplayName("手工触发日志清理要有设置管理权限 —— 「能看监控」不等于「能删数据」")
    void logRetentionEndpointNeedsManagePermission() {
        UserService userService = mock(UserService.class);
        when(userService.hasPermission(anyLong(), anyString())).thenReturn(false);
        loginAs(1L, "operator");

        PermissionInterceptor it = interceptor(userService);

        // 只读监控页：有 monitor:view 就够
        when(userService.hasPermission(1L, "monitor:view")).thenReturn(true);
        assertTrue(pass(it, "GET", "/api/monitor/overview"), "看监控不该被挡");

        // 触发清理：monitor:view 不够，要 setting:manage
        BusinessException e = assertThrows(BusinessException.class,
                () -> pass(it, "POST", "/api/monitor/log-retention/prune"));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("setting:manage"),
                "错误信息要说清缺哪个权限，否则运维只能猜。实际：" + e.getMessage());
    }

    @Test
    @DisplayName("有 setting:manage 的人可以触发清理")
    void managePermissionPasses() {
        UserService userService = mock(UserService.class);
        when(userService.hasPermission(1L, "monitor:view")).thenReturn(true);
        when(userService.hasPermission(1L, "setting:manage")).thenReturn(true);
        loginAs(1L, "admin");

        assertTrue(pass(interceptor(userService), "POST", "/api/monitor/log-retention/prune"));
    }

    @Test
    @DisplayName("细规则不能被粗规则抢走 —— 最长前缀优先")
    void longestPrefixWins() throws Exception {
        // 直接问 matchRule 命中了哪一条，而不是从"能不能过"倒推 ——
        // 后者要挑一个恰好两种规则结果不同的路径，很难有，且说明不了问题。
        java.lang.reflect.Method m = PermissionInterceptor.class
                .getDeclaredMethod("matchRule", String.class);
        m.setAccessible(true);

        String[] sub = (String[]) m.invoke(null, "/api/monitor/log-retention/prune");
        assertEquals("monitor:view", sub[0], "读仍是监控的读权限");
        assertEquals("setting:manage", sub[1],
                "写要用细规则那条，不是 /api/monitor 的 null");

        String[] overview = (String[]) m.invoke(null, "/api/monitor/overview");
        assertEquals("monitor:view", overview[0]);
        assertNull(overview[1], "普通监控接口的写权限仍是 null");
    }

    @Test
    @DisplayName("没有登录态一律拒绝 —— 不能因为漏配规则就当匿名放行")
    void anonymousIsRejected() {
        UserService userService = mock(UserService.class);
        PermissionInterceptor it = interceptor(userService);

        BusinessException e = assertThrows(BusinessException.class,
                () -> pass(it, "GET", "/api/tasks"));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), e.getCode());
        verify(userService, never()).hasPermission(anyLong(), anyString());
    }

    @Test
    @DisplayName("没配规则的接口只要求登录 —— 新模块上线不该被老规则误伤")
    void unconfiguredPrefixOnlyNeedsLogin() {
        UserService userService = mock(UserService.class);
        loginAs(2L, "someone");

        assertTrue(pass(interceptor(userService), "GET", "/api/some-new-module/thing"));
    }

    @Test
    @DisplayName("健康检查与登录本身不能要权限，否则登录完第一件事就是 403")
    void publicPathsSkipChecks() {
        UserService userService = mock(UserService.class);
        PermissionInterceptor it = interceptor(userService);

        assertTrue(pass(it, "GET", "/api/health"));
        assertTrue(pass(it, "POST", "/api/auth/login"));
        assertTrue(pass(it, "GET", "/api/users/me"));
        verify(userService, never()).hasPermission(anyLong(), anyString());
    }

    @Test
    @DisplayName("非 /api 的路径直接放行 —— 拦截器只管业务接口")
    void nonApiPathsPassThrough() {
        UserService userService = mock(UserService.class);
        assertTrue(pass(interceptor(userService), "GET", "/index.html"));
    }
}
