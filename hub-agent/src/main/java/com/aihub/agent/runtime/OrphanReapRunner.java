package com.aihub.agent.runtime;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时执行孤儿进程回收。
 *
 * <p>顺序放最前（{@code @Order(-1)}）：Agent 发现会真的拉起 ACP 子进程，如果先发现再回收，
 * 回收时看到的"父进程是 1 的 agent 进程"里就可能混进刚刚我们自己起的那些。
 * 先清场，再发现，界限才干净。
 */
@Component
@Order(-1)
public class OrphanReapRunner implements ApplicationRunner {

    private final OrphanProcessReaper reaper;

    public OrphanReapRunner(OrphanProcessReaper reaper) {
        this.reaper = reaper;
    }

    @Override
    public void run(ApplicationArguments args) {
        reaper.reap();
    }
}
