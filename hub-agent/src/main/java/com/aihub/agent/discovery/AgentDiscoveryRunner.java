package com.aihub.agent.discovery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ApplicationArguments;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 启动时自动发现 Agent。
 *
 * <p>异步执行：探测要真实拉起 ACP 子进程并等握手，可能耗时十几秒，
 * 不能拖慢 Hub 启动（第一阶段实测启动 4.169s，加上同步探测会变 20s+）。
 * 失败只记日志，启动流程继续 —— Agent 不可用不该导致 Hub 起不来。
 */
@Component
public class AgentDiscoveryRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentDiscoveryRunner.class);

    private final AgentDiscoveryService discoveryService;

    public AgentDiscoveryRunner(AgentDiscoveryService discoveryService) {
        this.discoveryService = discoveryService;
    }

    @Override
    @Async
    public void run(ApplicationArguments args) {
        log.info("开始自动发现 Agent…");
        try {
            var results = discoveryService.discoverAll();
            results.forEach(r -> log.info("发现 {} → {}{}", r.agentKey(), r.status(),
                    r.error() == null ? "" : (" (" + r.error() + ")")));
        } catch (Exception e) {
            log.error("Agent 自动发现失败（不影响启动）", e);
        }
    }
}
