package com.aihub.monitor.vo;

/**
 * 一条告警。
 *
 * <p><b>为什么要带 {@code hint} 而不只是 {@code message}</b>：页面上"有 Agent 处于异常"
 * 这种提示没用 —— 用户看完不知道该做什么。每条告警必须给出下一步动作，
 * 否则它会和几百条日志一样被无视，监控就等于没做。
 *
 * @param level   CRITICAL / WARN / INFO
 * @param kind    机器可读的分类，前端据此配色与筛选用
 * @param message 一句话说清发生了什么
 * @param hint    建议的下一步动作
 */
public record Alert(String level, String kind, String message, String hint) {

    public static final String LEVEL_CRITICAL = "CRITICAL";
    public static final String LEVEL_WARN = "WARN";
    public static final String LEVEL_INFO = "INFO";

    public static Alert critical(String kind, String message, String hint) {
        return new Alert(LEVEL_CRITICAL, kind, message, hint);
    }

    public static Alert warn(String kind, String message, String hint) {
        return new Alert(LEVEL_WARN, kind, message, hint);
    }

    public static Alert info(String kind, String message, String hint) {
        return new Alert(LEVEL_INFO, kind, message, hint);
    }

    /** 排序权重：越严重的越靠前，页面不用自己排。 */
    public int weight() {
        return switch (level) {
            case LEVEL_CRITICAL -> 0;
            case LEVEL_WARN -> 1;
            default -> 2;
        };
    }
}
