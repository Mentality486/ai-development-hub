package com.aihub.task.workflow;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 按上下文挑一个引擎。
 *
 * <p>用 Spring 注入 {@code List<WorkflowEngine>} 而不是自己扫包：
 * 别人加引擎只要标 {@code @Component}，这里不用改一行——
 * 这正是"扩展点"该有的样子。自己扫包还得处理 classpath 扫描失败、
 * 类加载顺序等问题，得不偿失。
 *
 * <p><b>排序必须稳定</b>：先按 {@code priority} 升序，再按 {@code name} 字典序。
 * 只按 priority 排的话，两个同优先级引擎的先后取决于 Spring 返回 List 的顺序，
 * 那是没有保证的——同一份任务在不同机器上可能走不同引擎，
 * 而报告里只会写"验收通过/失败"，排查时根本对不上。
 */
@Component
public class WorkflowRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkflowRegistry.class);

    private final List<WorkflowEngine> engines;

    public WorkflowRegistry(List<WorkflowEngine> discovered) {
        this.engines = discovered == null
                ? List.of()
                : discovered.stream()
                        .sorted(Comparator.comparingInt(WorkflowEngine::priority)
                                .thenComparing(WorkflowEngine::name))
                        .collect(Collectors.toUnmodifiableList());
        if (this.engines.isEmpty()) {
            // 不抛异常：验收阶段抛异常会把任务判成"执行异常"，而"没有引擎"
            // 本身是可以降级处理的（用兜底引擎照样能完成任务，只是不验证）。
            log.error("没有任何工作流引擎被注册，验收将一律记为 SKIPPED");
        } else {
            log.info("工作流引擎已加载 {} 个：{}", this.engines.size(),
                    this.engines.stream().map(WorkflowEngine::name).collect(Collectors.joining(", ")));
        }
    }

    /** 全部引擎，已按优先级与名称排好序（供接口展示）。 */
    public List<WorkflowEngine> all() {
        return Collections.unmodifiableList(engines);
    }

    /**
     * 为上下文选一个引擎。
     *
     * <p>逐个问 {@code supports}，任何一个抛异常都跳过它继续问下一个——
     * 一个写坏的扩展引擎不该让整个验收流程瘫痪。
     */
    public Optional<WorkflowEngine> select(WorkflowContext ctx) {
        for (WorkflowEngine engine : engines) {
            try {
                if (engine.supports(ctx)) {
                    return Optional.of(engine);
                }
            } catch (RuntimeException e) {
                log.warn("工作流引擎 {} 判断是否支持时出错，跳过它：{}", engine.name(), e.toString());
            }
        }
        return Optional.empty();
    }
}
