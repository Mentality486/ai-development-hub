package com.aihub.task.dispatch;

/**
 * 失败后是否该自动重试的判定。
 *
 * <p>抽成独立的纯函数类而不是写在 {@code TaskDispatcher.failTask} 里，是因为
 * 那个方法要构造 10 个依赖才能跑起来，测它等于测一堆 mock 的编排；
 * 而真正容易出错的判断（次数边界、哪些原因重跑没用）可以在这里一行一个用例钉死。
 *
 * <p><b>为什么要有"重跑没用"这一类</b>：{@code dispatch.retry.max} 配成 2
 * 意味着每个失败任务会多跑两轮完整执行。但"主执行 Agent 已被删除"这类失败
 * 再怎么重跑也还是同样的结果 —— 白白多烧两轮时间和两次编译，
 * 还可能把工作区搞得更脏。
 */
public final class AutoRetryPolicy {

    // 说明：autoRetry 只在"失败原因不是永久性"时触发，且次数由 hub_setting 的
    // dispatch.retry.max 控制。失败原因里的 PERMANENT 关键字是硬编码的 ——
    // 它们的共同点是"重跑一次结果也一样"，重试只会白烧时间和模型调用。

    /**
     * 重跑也不会改变结果的原因关键词。
     *
     * <p>用关键词而不是枚举：{@code failTask} 的 reason 是十几处拼出来的自然语言，
     * 改成枚举要动全部调用点，收益不抵成本。漏判的代价只是多重试一次，可以接受；
     * 误判的代价是本来能好的任务不再重试，所以这里只放明确属于"环境/配置缺失"的词。
     */
    private static final String[] PERMANENT = {
            "不存在或已被删除",   // Agent 被删了，重跑时还是找不到
            "没有可调度的 Agent", // 一个能用的都没有，等着也不会变出来
            "项目未注册",
            "工作目录",           // 路径非法，重跑还是同一份参数
            // 审批被驳回/过期：重跑会立刻再建一张同样被驳回的单，无限循环。
            // 这条是 S7 修复时必须加上的 —— 否则自动重试会把"人已经否决过"
            // 这件事变成每隔几分钟弹一次审批请求。
            "审批被驳回",
            "审批过期",
            // 测试未通过：重试是把同一个步骤原样再跑一遍，Agent 拿不到上一次的
            // 测试输出，所以它既不知道自己把哪条用例改红了、也无从修起。
            // 更常见的原因是"这个项目本来就有红用例"（mgiot-pms 实测 3 条），
            // 那种情况下重跑多少次都是一样的结果，白烧两轮 Agent 调用和编译。
            // 自动重试关掉不代表不让重试：用户看完失败详情点「重试」，是带判断的动作。
            "测试未通过",
    };

    private AutoRetryPolicy() {
    }

    /**
     * @param maxRetry  配置的上限，{@code <= 0} 表示关闭自动重试
     * @param retryCount 已经重试过几次（库里的 {@code retry_count}）
     * @param reason     本次失败原因，可为 null
     */
    public static boolean shouldRetry(int maxRetry, Integer retryCount, String reason) {
        if (maxRetry <= 0) {
            return false;
        }
        int used = retryCount == null ? 0 : retryCount;
        if (used >= maxRetry) {
            return false;
        }
        return !permanent(reason);
    }

    /** 该原因是否属于"重跑也没用"。 */
    public static boolean permanent(String reason) {
        if (reason == null || reason.isBlank()) {
            return false;
        }
        for (String kw : PERMANENT) {
            if (reason.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 给用户看的说明：为什么这次（没）重试。
     *
     * <p>写清楚比只写"已重试"重要 —— 用户看到任务又跑了一遍但不知道是自动的，
     * 会以为是系统 bug 在重复执行。
     */
    public static String explain(int maxRetry, Integer retryCount, String reason) {
        int used = retryCount == null ? 0 : retryCount;
        if (maxRetry <= 0) {
            return "未开启自动重试，需要手动点「重试」";
        }
        if (used >= maxRetry) {
            return "已用完 " + maxRetry + " 次自动重试，需要人工判断原因";
        }
        if (permanent(reason)) {
            return "该失败原因重跑也不会改变，不再自动重试";
        }
        return "将自动重新入队（第 " + (used + 1) + "/" + maxRetry + " 次）";
    }
}
