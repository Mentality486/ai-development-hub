package com.aihub.web.security;

import com.aihub.system.user.UserService;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 注册权限拦截器。 */
@Configuration
public class WebSecurityConfig implements WebMvcConfigurer {

    private final UserService userService;

    public WebSecurityConfig(UserService userService) {
        this.userService = userService;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new PermissionInterceptor(userService))
                // 全量挂，具体拦哪些由拦截器内部按前缀判断 ——
                // 用 addPathPatterns 在这里列举的话，新接口路径漏配就是敞开
                .addPathPatterns("/api/**");
    }
}
