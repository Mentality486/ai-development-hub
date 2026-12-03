package com.aihub.task.workflow;

import java.util.List;

/**
 * 一次验收的结果。
 *
 * <p>字段与 {@code hub_task} 的 build_result / test_result / diff_stat 一一对应，
 * 不是随手拼的字符串：这些值会直接写进库并显示在任务详情页。
 *
 * @param build      编译结果：SUCCESS / FAILED / SKIPPED
 * @param test       测试结果：SUCCESS / FAILED / SKIPPED
 * @param summary    一句话结论，会进任务结果摘要
 * @param detail     失败详情，会进任务错误原因（空串表示没有）
 * @param logs       过程日志，按 {@code [类型, 级别, 内容]} 三元组，由调度器落库
 */
public record VerifyResult(
        String build,
        String test,
        String summary,
        String detail,
        List<LogLine> logs) {

    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String SKIPPED = "SKIPPED";

    /** 一条过程日志。 */
    public record LogLine(String type, String level, String message) {
        public static LogLine info(String type, String message) {
            return new LogLine(type, "INFO", message);
        }

        public static LogLine warn(String type, String message) {
            return new LogLine(type, "WARN", message);
        }

        public static LogLine error(String type, String message) {
            return new LogLine(type, "ERROR", message);
        }
    }

    /**
     * 编译是否失败。
     *
     * <p>注意与下面同名的静态工厂 {@link #buildFailed(String, java.util.List)} 区分：
     * 那是造结果的，这是判断结果的。名字撞了一次差点写成
     * {@code if (VerifyResult.buildFailed(result.build()))}——把字符串传给了工厂方法，
     * 编译器报"参数个数不对"才发现。
     */
    public boolean buildFailed() {
        return FAILED.equals(build);
    }

    public static VerifyResult skipped(String summary, List<LogLine> logs) {
        return new VerifyResult(SKIPPED, SKIPPED, summary, "", logs);
    }

    public static VerifyResult buildFailed(String detail, List<LogLine> logs) {
        return new VerifyResult(FAILED, SKIPPED, "编译失败", detail, logs);
    }

    public static VerifyResult ok(String summary, List<LogLine> logs) {
        return new VerifyResult(SUCCESS, SUCCESS, summary, "", logs);
    }
}
