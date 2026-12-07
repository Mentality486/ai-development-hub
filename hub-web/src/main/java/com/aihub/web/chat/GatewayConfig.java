package com.aihub.web.chat;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关口令的装配。
 *
 * <p>单独一个配置类而不是把 {@code @Component} 挂在 {@link GatewayToken} 上：
 * 那个类的构造器吃一个"逗号分隔的口令串"，让 Spring 去猜该注入什么是猜不出来的
 * （会去找一个 String bean，然后启动失败）。这种"构造器参数不是依赖、而是配置值"
 * 的类，用 {@code @Bean} 手工造最省事。
 */
@Configuration
public class GatewayConfig {

    @Bean
    public GatewayToken gatewayToken() {
        return GatewayToken.fromEnv();
    }
}
