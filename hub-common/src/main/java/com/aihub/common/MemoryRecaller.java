package com.aihub.common;

/**
 * 记忆召回口子。
 *
 * <p><b>为什么定义在 hub-common 而不是 hub-memory</b>：调用方是 {@code hub-system}
 * 里的 {@code CommandService}（拼系统提示词时要用），实现方是 {@code hub-memory}。
 * 接口放在任一方都会造成循环依赖或"删掉模块就编译不过"，放 hub-common 两边都能依赖它。
 *
 * <p><b>为什么入参是显式的三个 id 而不是一个 sessionKey</b>：会话键是哈希过的
 * （见 {@code ChannelIdentityService}），从它反推用户 id 不可能；而记忆要按
 * "这个人 / 这个项目 / 这个 Agent"分层取。让调用方把已知的维度显式传进来，
 * 实现方就不用猜，也不会因为键格式变了而静默失效。
 *
 * <p>没有实现时（比如单测只跑 hub-system）返回空串 —— 记忆是增强，缺了不能影响对话。
 */
public interface MemoryRecaller {

    /**
     * 召回相关记忆并拼成可注入系统提示词的文本。
     *
     * @param userKey   当前用户标识，可空。统一用<b>系统账号的登录名</b>（"admin"）。
     *                  网页端来自 {@code WhoAmI.username()}，微信端由
     *                  {@code WeChatInboundService} 把绑定的系统账号翻译成登录名 ——
     *                  两边必须是同一个值，否则同一个人在网页上说过的偏好在微信里
     *                  一律不认，而且不报错
     * @param projectId 当前项目 id，可空
     * @param agentKey  当前 Agent key，可空
     * @return 拼好的文本；无记忆或模块未就绪时返回空串
     */
    String recall(String userKey, Long projectId, String agentKey);

    /** 实现方是否可用，让调用方能区分"没记忆"与"记忆模块没装"。 */
    default boolean available() {
        return true;
    }

    /** 空实现：没有记忆模块时用它兜底，避免调用方处处判 null。 */
    MemoryRecaller NONE = (userKey, projectId, agentKey) -> "";
}
