package com.aihub.security;

import com.aihub.common.ErrorCode;
import com.aihub.common.R;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/** 从 Authorization: Bearer <token> 解析 JWT 并设置安全上下文。 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtService jwtService, ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // /v1 是给外部网关（WeClaw）用的 OpenAI 兼容入口，它带的是共享口令而不是 JWT。
        // 这类路径的鉴权由控制器自己做 —— 在这里解析只会把口令当坏 JWT 拒掉。
        String path = request.getRequestURI();
        if (path != null && path.startsWith("/v1/")) {
            filterChain.doFilter(request, response);
            return;
        }
        String token = resolveToken(request);
        if (token == null) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            Claims claims = jwtService.parseToken(token);
            String username = claims.get("username", String.class);
            String userId = claims.getSubject();
            var principal = new LoginUser(Long.valueOf(userId), username);
            var authentication = new UsernamePasswordAuthenticationToken(
                    principal, null,
                    List.of(new SimpleGrantedAuthority("ROLE_USER")));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } catch (JwtException | IllegalArgumentException e) {
            SecurityContextHolder.clearContext();
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(), R.fail(ErrorCode.UNAUTHORIZED));
        }
    }

    /**
     * 取令牌：优先请求头，其次 {@code ?token=}。
     *
     * <p>为什么要支持 query：浏览器 EventSource 不能自定义请求头，
     * 而实时日志必须用它（单向推送 + 自动重连 + 天然 GET）。只在 SSE 路径上兜底，
     * 避免把令牌扩散到所有接口的 URL 里（URL 会进访问日志与浏览器历史）。
     */
    private String resolveToken(HttpServletRequest request) {
        String auth = request.getHeader(HEADER);
        if (auth != null && auth.startsWith(PREFIX)) {
            return auth.substring(PREFIX.length());
        }
        String path = request.getRequestURI();
        if (path != null && path.endsWith("/stream")) {
            String q = request.getParameter("token");
            if (q != null && !q.isBlank()) {
                return q;
            }
        }
        return null;
    }

    /** 安全上下文中的登录用户。 */
    public record LoginUser(Long id, String username) {
    }
}
