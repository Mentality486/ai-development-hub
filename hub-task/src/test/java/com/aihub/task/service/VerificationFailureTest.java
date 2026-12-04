package com.aihub.task.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收口径：编译红、测试红都算没通过。
 *
 * <p>为什么要专门守这个：修改前 {@code runTask} 只判 {@code "FAILED".equals(build)}，
 * 测试红了照样 {@code transition(SUCCESS)}。实测 TASK-10122 的日志原文是
 * 「任务成功：编译通过，测试失败」，微信那头收到的也是"成功"。
 *
 * <p>这条链路上有一个特别容易写反的地方：{@code VerifyResult} 里的
 * {@code test = SKIPPED} 表示"这个项目没有测试命令"或"引擎不适用"，
 * 它<b>不是</b>失败。把它也判成失败，所有没配 {@code test_command} 的
 * Node 项目就永远成功不了。
 */
class VerificationFailureTest {

    @Test
    @DisplayName("全部通过 → 没有理由，任务可以成功")
    void allGreenPasses() {
        assertNull(TaskDispatcher.verificationFailure("SUCCESS", "SUCCESS", ""));
    }

    @Test
    @DisplayName("编译红 → 失败，且理由明说编译没过")
    void buildFailureRejects() {
        String why = TaskDispatcher.verificationFailure("FAILED", "SKIPPED", "缺少分号");
        assertNotNull(why, "编译没过必须判失败");
        assertTrue(why.contains("编译"), why);
        assertTrue(why.contains("缺少分号"), "理由要带上真正的报错，否则用户只能自己翻日志：" + why);
    }

    @Test
    @DisplayName("编译过但测试红 → 也判失败（这一条就是本次改的口径）")
    void testFailureRejectsEvenWhenBuildPasses() {
        String why = TaskDispatcher.verificationFailure("SUCCESS", "FAILED", "Tests run: 3, Failures: 1");
        assertNotNull(why, "测试红了不能记成功 —— 否则成功率统计全是假的");
        assertTrue(why.contains("测试"), why);
        assertTrue(why.contains("Failures: 1"), "要把失败的用例带上：" + why);
    }

    @Test
    @DisplayName("测试没跑（SKIPPED）不算失败")
    void skippedTestIsNotFailure() {
        assertNull(TaskDispatcher.verificationFailure("SUCCESS", "SKIPPED", ""),
                "没配测试命令不代表改坏了，判失败会让这类项目永远成功不了");
    }

    @Test
    @DisplayName("两个都红时，先说编译")
    void bothRedReportsBuildFirst() {
        String why = TaskDispatcher.verificationFailure("FAILED", "FAILED", "boom");
        assertNotNull(why);
        assertTrue(why.contains("编译"), "两个都红时，编译是更靠前的拦路虎，先说它：" + why);
    }

    @Test
    @DisplayName("detail 为空时不留下悬空的冒号")
    void blankDetailHasNoDanglingColon() {
        String why = TaskDispatcher.verificationFailure("SUCCESS", "FAILED", "  ");
        assertNotNull(why);
        assertTrue(why.indexOf('：') < 0 || why.endsWith("了不判成功"),
                "没有详情就不该出现「：」后面的空白：" + why);
    }
}
