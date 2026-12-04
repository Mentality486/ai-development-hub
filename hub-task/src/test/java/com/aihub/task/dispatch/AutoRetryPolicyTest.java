package com.aihub.task.dispatch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动重试判定的边界。
 *
 * <p>这些用例的重点不是"能返回 true/false"，而是钉住几个真会出事的边界：
 * 次数用尽的判断用的是 {@code >=} 而不是 {@code >}（写成 {@code >} 会多跑一次，
 * 配置 2 实际跑 3 次）；{@code retry_count} 为 null 时不能当异常处理
 * （老数据这一列可能没有值）。
 */
class AutoRetryPolicyTest {

    @Test
    void retriesWhenUnderLimit() {
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, "执行超时"));
        assertTrue(AutoRetryPolicy.shouldRetry(2, 1, "执行超时"));
    }

    @Test
    void stopsExactlyAtLimit() {
        // 配 2 次 = 最多重试 2 次。用到第 2 次之后必须停，
        // 写成 used > max 会变成 3 次。
        assertFalse(AutoRetryPolicy.shouldRetry(2, 2, "执行超时"));
        assertFalse(AutoRetryPolicy.shouldRetry(2, 3, "执行超时"));
    }

    @Test
    void zeroMeansDisabled() {
        assertFalse(AutoRetryPolicy.shouldRetry(0, 0, "执行超时"));
    }

    @Test
    void negativeMaxIsAlsoDisabled() {
        // 页面把下限锁在 0，但库里可能被手工改成 -1。
        assertFalse(AutoRetryPolicy.shouldRetry(-1, 0, "执行超时"));
    }

    @Test
    void nullRetryCountTreatedAsZero() {
        // 迁移 V5 有 DEFAULT 0，但早期数据或手工插入可能是 NULL。
        // 当 0 处理意味着"还能重试几次"，当异常处理则是直接崩掉整个失败路径。
        assertTrue(AutoRetryPolicy.shouldRetry(2, null, "执行超时"));
    }

    @Test
    void doesNotRetryWhenAgentIsGone() {
        assertTrue(AutoRetryPolicy.permanent("主执行 Agent 不存在或已被删除"));
        assertFalse(AutoRetryPolicy.shouldRetry(5, 0, "主执行 Agent 不存在或已被删除"));
    }

    @Test
    void doesNotRetryWhenNothingDispatchable() {
        assertFalse(AutoRetryPolicy.shouldRetry(5, 0, "没有可调度的 Agent，任务未执行"));
    }

    @Test
    void doesNotRetryOnBadWorkdir() {
        assertFalse(AutoRetryPolicy.shouldRetry(5, 0, "工作目录不在允许的白名单内"));
    }

    @Test
    void retriesOrdinaryFailures() {
        // 这些才是自动重试存在的意义：Agent 偶发超时、模型返回空、
        // 编译偶发 OOM —— 换一次可能就好了。
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, "步骤 1 执行失败：执行超时"));
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, "编译验收未通过：mvn compile 返回 1"));
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, "执行异常：Connection reset"));
    }

    @Test
    void nullReasonIsNotPermanent() {
        // 拿不到原因时宁可多试一次，也不要因为信息缺失就放弃。
        assertFalse(AutoRetryPolicy.permanent(null));
        assertFalse(AutoRetryPolicy.permanent(""));
        assertFalse(AutoRetryPolicy.permanent("   "));
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, null));
    }

    @Test
    void explainTellsUserWhichNumberAttempt() {
        String msg = AutoRetryPolicy.explain(2, 0, "执行超时");
        assertTrue(msg.contains("1/2"), msg);
    }

    @Test
    void explainMentionsManualRetryWhenExhausted() {
        // 用户看到任务反复失败但不知道还能不能救 —— 要说清"该人工看原因了"。
        String msg = AutoRetryPolicy.explain(2, 2, "执行超时");
        assertTrue(msg.contains("人工"), msg);
    }

    @Test
    void explainSaysWhyItGaveUpImmediately() {
        String msg = AutoRetryPolicy.explain(5, 0, "主执行 Agent 不存在或已被删除");
        assertTrue(msg.contains("重跑也不会改变"), msg);
    }

    @Test
    void explainWhenFeatureOff() {
        String msg = AutoRetryPolicy.explain(0, 0, "执行超时");
        assertTrue(msg.contains("手动"), msg);
        assertFalse(msg.contains("第 1"), msg);
    }

    @Test
    void boundaryIsInclusiveOnBothSides() {
        // max=1：0 次用过还能试，1 次用过就停。
        assertTrue(AutoRetryPolicy.shouldRetry(1, 0, "超时"));
        assertFalse(AutoRetryPolicy.shouldRetry(1, 1, "超时"));
    }

    @Test
    void permanentCheckIsSubstringBased() {
        // reason 是各处拼出来的长句，关键词必须能命中句中被包裹的形态，
        // 而不是只匹配"整句等于关键词"。
        assertTrue(AutoRetryPolicy.permanent("任务失败：项目未注册，请先在项目管理里添加"));
        assertFalse(AutoRetryPolicy.permanent("任务失败：步骤 1 执行超时"));
    }

    @Test
    @DisplayName("测试未通过不自动重试：重跑拿不到上次的用例输出，也不会自己变绿")
    void redTestsAreNotRetriedAutomatically() {
        String reason = "测试未通过（编译已通过）。测试红了不判成功：Tests run: 3, Failures: 1";
        assertTrue(AutoRetryPolicy.permanent(reason), "测试红属重跑没用的一类");
        assertFalse(AutoRetryPolicy.shouldRetry(2, 0, reason));
        // 但人工点「重试」不受这个限制 —— 这里守的只是"别自动连烧两轮"。
        assertTrue(AutoRetryPolicy.shouldRetry(2, 0, "执行超时"), "其它原因照旧可重试");
    }
}
