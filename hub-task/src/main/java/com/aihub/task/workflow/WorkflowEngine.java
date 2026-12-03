package com.aihub.task.workflow;

/**
 * 验收策略扩展点。
 *
 * <p><b>为什么要有这个接口</b>：原实现把"Maven 编译 + JUnit 测试"写死在
 * {@code TaskDispatcher.verify()} 里。接第二种工程类型就得改那个 800 行的类，
 * 而它是整个执行链路的核心，改错了所有任务一起坏。需求里"支持后续扩展新的工作流"
 * 指的就是这件事。
 *
 * <p><b>怎么加一个</b>：实现本接口并注册成 Spring Bean 即可，不需要改调度器。
 * 选择顺序见 {@link WorkflowRegistry}——{@link #supports} 返回 true 的引擎里
 * 优先级数值最小的胜出；同优先级按 {@link #name()} 字典序，保证结果稳定
 * （否则两台机器上同一任务可能走不同引擎，排查时对不上）。
 *
 * <p><b>不要在这里做</b>：改任务状态、发通知、删文件。引擎只负责"跑命令、判结果"，
 * 状态流转归调度器，这样引擎出错也不会把任务卡在中间态。
 */
public interface WorkflowEngine {

    /** 稳定的标识，写进日志。改名会让历史日志对不上，别为好看而改。 */
    String name();

    /** 展示名，给日志和接口用。 */
    String displayName();

    /**
     * 越小越优先。
     *
     * <p>内置引擎用 0-99，扩展引擎建议 100 以上——这样增加新引擎不会抢走
     * 内置引擎本该处理的任务。想覆盖内置行为时必须显式了解自己在做什么。
     */
    default int priority() {
        return 100;
    }

    /**
     * 这个引擎能不能处理该上下文。
     *
     * <p>实现必须容忍工作区不存在的目录、读不到的权限、null 字段——
     * 它在验收阶段被调用，此时任何异常都会把任务判成"执行异常"。
     * 判不准时返回 false 而不是抛异常。
     */
    boolean supports(WorkflowContext ctx);

    /** 执行验收。返回结果而不是抛异常：失败是用返回值表达的，不是用异常。 */
    VerifyResult verify(WorkflowContext ctx, CommandRunner runner);
}
