package com.aihub.common;

/**
 * 执行 Agent 清单口子：让"小明"知道自己能把活派给谁、对方现在忙不忙。
 *
 * <p><b>为什么必须由真实数据生成</b>：这一节曾经是三条写死的字符串
 * （Claude Code 擅长 Java、Codex 擅长审查、OpenCode 擅长辅助开发）。
 * 后果是提示词里永远说这三个 Agent 可用，而实际上：
 * <ul>
 *   <li>某个 Agent 没装、没认证、或者正在离线，小明照样跟用户说"我派给 Codex"；</li>
 *   <li>用户在能力配置页把 Claude Code 的 Java 权重从 95 调到 20，
 *       提示词里那句话一个字都不会变，小明还在照旧推荐它；</li>
 *   <li>新增了第四个 Agent，提示词里根本不会出现。</li>
 * </ul>
 * 一句话：写死的清单会随着系统演进而变成假话，而假话是这套系统最不能有的东西。
 *
 * <p><b>为什么定义在 hub-common</b>：同 {@link ProjectDigest}。
 * 调用方 {@code hub-system}，实现方 {@code hub-agent}，中间用窄接口接通。
 */
public interface AgentDigest {

    /**
     * 拼好的 Agent 清单文本，可直接追加到 system prompt。
     *
     * <p>读不到时返回空串，由调用方说明"当前读不到" ——
     * 不能退回一份写死的清单，那等于用假数据填坑。
     */
    String digest();

    /** 空实现：没有 hub-agent 模块时用它兜底。 */
    AgentDigest NONE = () -> "";
}
