package com.aihub.common;

/**
 * 审计埋点接口。
 *
 * <p><b>为什么是接口而不是直接依赖 AuditService</b>：{@code hub-agent} 只依赖
 * {@code hub-common}，而 {@code AuditService} 在 {@code hub-system} 里。
 * 让 hub-agent 反向依赖 hub-system 会造成循环依赖（hub-system 已经依赖 hub-common）。
 * 所以这里只声明"要留痕"这件事，实现由上层注入。
 *
 * <p>与 {@code MemoryRecaller} 同一套路：可选模块，没有实现时用 {@link #NONE} 兜底。
 */
public interface AuditSink {

    /**
     * 记一次被拒绝的操作。
     *
     * @param targetType 资源类型（TASK / AGENT / RUNTIME…）
     * @param targetId   资源标识
     * @param summary    一句话说明被拒了什么
     * @param reason     拒绝原因（为什么不让做）
     */
    void denied(String action, String targetType, String targetId, String summary, String reason);

    /** 记一次正常操作。 */
    void ok(String action, String targetType, String targetId, String summary, String detail);

    /** 是否可用。没有实现时恒为 false，调用方可据此跳过昂贵的信息拼装。 */
    default boolean available() {
        return true;
    }

    /**
     * 空实现。
     *
     * <p><b>为什么不是抛异常</b>：单测和独立运行 hub-agent 时没有这个 bean，
     * 抛异常会让整个执行链路挂掉。审计缺失是可接受的（有日志兜底），
     * 执行失败不可接受。
     */
    AuditSink NONE = new AuditSink() {
        @Override
        public void denied(String action, String targetType, String targetId,
                           String summary, String reason) {
            // 无操作
        }

        @Override
        public void ok(String action, String targetType, String targetId,
                       String summary, String detail) {
            // 无操作
        }

        @Override
        public boolean available() {
            return false;
        }
    };

    // 与 AuditLog 常量保持一致，避免 hub-agent 反向依赖 hub-system
    String ACTION_EXECUTE = "EXECUTE";
    String ACTION_UPDATE = "UPDATE";
    String ACTION_DELETE = "DELETE";
    String ACTION_LOGIN = "LOGIN";
    String ACTION_LOGOUT = "LOGOUT";
    String TARGET_RUNTIME = "RUNTIME";
    String TARGET_AGENT = "AGENT";
    String TARGET_CHANNEL = "CHANNEL";
}
