package com.aihub.agent.runtime;

/**
 * 查一个 Agent 的信任级别。
 *
 * <p><b>为什么是接口而不是直接注入 {@code AgentRegistryMapper}</b>：
 * {@code hub-approval} 依赖 {@code hub-agent}，但这个读取动作的调用方在审批侧，
 * 而审批侧不该知道 Agent 是存在库里还是配置里。窄接口让它只依赖"能问一句"这件事，
 * 单测里也能给一个固定返回值，不必搭数据库。
 *
 * <p>{@link #STANDARD} 是"没有实现方"时的兜底：按标准级别处理，也就是
 * 该批的还是要批。宁可多问一句，也不要在缺实现的情况下悄悄放开。
 */
@FunctionalInterface
public interface AgentTrust {

    /** 取不到实现时按标准级别（既不放松也不收紧）。 */
    AgentTrust STANDARD = agentKey -> TrustLevel.STANDARD;

    /**
     * @param agentKey Agent 标识（claude-code / codex / opencode …），可能为空
     * @return 信任级别，永不为 null
     */
    TrustLevel of(String agentKey);
}
