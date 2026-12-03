package com.aihub.agent.runtime;

/**
 * Agent 的"中转接法"。
 *
 * <p>三个已知工具改写配置的方式互不兼容（Claude 用环境变量、Codex 必须写 config.toml、
 * OpenCode 写 JSON），所以真正决定用哪套写法的不是 Agent 名字，而是它属于哪一族。
 *
 * <p>把这件事抽成枚举而不是继续在 {@link AgentModelRelay} 里 switch 字符串，
 * 是为了让"接入一个新 Agent"变成改配置而不是改代码 —— 见 {@link AgentAdapterRegistry}。
 */
public enum RelayFlavor {

    /** 纯环境变量：{@code ANTHROPIC_BASE_URL} / {@code ANTHROPIC_MODEL} / {@code CLAUDE_CONFIG_DIR}。 */
    CLAUDE,

    /** 必须写 {@code CODEX_HOME/config.toml} 声明自定义 provider。 */
    CODEX,

    /** 写 {@code OPENCODE_CONFIG} 指向的 JSON，模型名要 {@code provider/模型} 形式。 */
    OPENCODE,

    /**
     * 不认中转，按原生认证方式运行。
     *
     * <p>这是未知 Agent 的默认值，而不是抛异常：注册表里出现一个没见过的 Agent 时，
     * 它应当照常能跑（用自己登录好的账号），而不是让整条执行链路报错。
     */
    NONE;

    /** 从配置字符串解析，大小写不敏感，认不出来就回落 {@link #NONE}。 */
    public static RelayFlavor parse(String text) {
        if (text == null || text.isBlank()) {
            return NONE;
        }
        try {
            return valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return NONE;
        }
    }
}
