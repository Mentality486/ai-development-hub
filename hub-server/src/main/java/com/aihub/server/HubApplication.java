package com.aihub.server;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用入口。
 *
 * <p>{@code @EnableScheduling} 是任务调度器的必要条件：{@code TaskDispatcher.poll()}
 * 靠定时器从队列取任务。少了这个注解，任务会创建成功、永远排队不动——
 * 这种"静默不工作"比报错更难发现，所以在这里写清楚。
 */
@SpringBootApplication(scanBasePackages = "com.aihub")
@MapperScan("com.aihub.**.mapper")
@EnableAsync
@EnableScheduling
public class HubApplication {

    public static void main(String[] args) {
        SpringApplication.run(HubApplication.class, args);
    }
}
