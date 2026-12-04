package com.aihub.common;

import java.util.List;

/**
 * 小明的「手」：它能真正去查、去看、去派人干活的能力来源。
 *
 * <p><b>为什么要有这个东西</b>：在这之前小明只会说话。用户问「明天常州什么天气」，
 * 它只能答「我没有联网能力」；问「diewei 项目做到什么程度了」，它答「我这个会话里
 * 没有 diewei 的项目状态」，然后<b>反问</b>「要派 Agent 去查吗」。
 * 两句话单看都没错，连在一起就是问题 —— 一个研发总监不该手都没有，
 * 更不该在明明有 Agent 可派的时候先请示。
 *
 * <p><b>为什么定义在 hub-common</b>：调用方是 {@code hub-system}（跑工具循环），
 * 实现方分散在 {@code hub-system}（联网）与 {@code hub-channel}（派活要建任务、
 * 要认项目）。接口放任一侧都会成环，与 {@link MemoryRecaller}、
 * {@link ProjectDigest} 是同一套取舍。
 *
 * <p><b>为什么 execute 接字符串参数而不是强类型入参</b>：参数是模型按 JSON Schema
 * 生成的，形状由声明决定。用 {@code (name, argsJson)} 分发，新增一个工具只要改
 * 两处（加一条声明、加一个 case），不用动接口、不用改所有实现类。
 *
 * <p><b>失败必须返回文字而不是抛异常</b>：工具失败是常态（网络不通、网页 404、
 * Agent 全离线）。模型要看到失败原因才能换一个查法、或者如实告诉用户。
 * 抛异常会把整轮对话打断，用户只拿到一个红色错误框，什么答案都没有。
 */
public interface ToolBox {

    /**
     * 声明这个实现提供哪些工具。空列表表示这组能力不可用。
     *
     * <p>声明会原样发给模型，描述直接决定它调不调用 —— 写得太笼统，
     * 它就只在被明确要求时才用，等于白给。
     */
    List<ToolSpec> tools();

    /**
     * 执行一次调用。
     *
     * @param name      工具名，来自模型返回的 {@code tool_calls[].function.name}
     * @param arguments 参数，JSON 字符串原文。模型偶尔会写坏，实现方必须自己兜住
     * @return 给模型看的结果文本；<b>永不抛异常</b>
     */
    String execute(String name, String arguments);

    /** 工具声明。与 {@code LlmClient.ToolSpec} 同构，这里重新定义是为了 hub-common 不依赖 hub-system。 */
    record ToolSpec(String name, String description, String parametersJson) {}

    /** 没有工具时的兜底：模型看不到任何工具，行为与改造前完全一致。 */
    ToolBox NONE = new ToolBox() {
        @Override
        public List<ToolSpec> tools() {
            return List.of();
        }

        @Override
        public String execute(String name, String arguments) {
            return "这个环境没有可用的工具。";
        }
    };
}
