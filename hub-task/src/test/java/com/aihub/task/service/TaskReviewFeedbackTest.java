package com.aihub.task.service;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStep;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复核否决之后，下一轮执行者到底看到了什么。
 *
 * <p>这组用例守的不是文案好看，而是一个具体的失败：TASK-10135 连跑三轮，
 * 三轮都被复核以同一句话否掉（"判合格时旧的记录事项不会被清空"），
 * 而三轮执行者从头到尾没被告知这句话 —— 因为重试是把同一句 description 再发一遍。
 * 结果任务 FAILED，改动留在没人知道的分支上。
 *
 * <p>所以断言只有两条：有意见时必须出现在发给 Agent 的文本里；
 * 没有意见时不许凭空多一段话（否则每轮都会让 Agent 去"修不存在的问题"）。
 */
class TaskReviewFeedbackTest {

    private static TaskStep step(String description) {
        TaskStep s = new TaskStep();
        s.setDescription(description);
        s.setSeq(1);
        s.setTitle("实施");
        return s;
    }

    private static HubTask task(String feedback) {
        HubTask t = new HubTask();
        t.setId(135L);
        t.setTaskNo("TASK-10135");
        t.setReviewFeedback(feedback);
        return t;
    }

    @Test
    @DisplayName("没有复核意见：原样发出步骤描述，不多一个字")
    void withoutFeedbackSendsDescriptionAsIs() {
        String sent = TaskDispatcher.stepPrompt(task(null), step("给 ProductSampleTest 加一个空值校验"));

        assertSame("给 ProductSampleTest 加一个空值校验", sent,
                "没有复核意见时不该改写步骤描述 —— 多出来的话会让 Agent 去修不存在的问题");
        assertFalse(sent.contains("复核"), "不该凭空出现复核相关的话");
    }

    @Test
    @DisplayName("有复核意见：原文必须进到发给 Agent 的话里")
    void withFeedbackCarriesTheOriginalText() {
        String review = "PmsProductSampleTestServiceImpl.java:521 把 recordNote 设为 null，"
                + "updateById 会跳过 null 字段，导致打回后重做时旧记录事项清不掉。";
        String sent = TaskDispatcher.stepPrompt(task(review), step("给 ProductSampleTest 加一个空值校验"));

        assertTrue(sent.startsWith("给 ProductSampleTest 加一个空值校验"),
                "原需求仍要排在最前面，Agent 得先知道自己要干什么");
        assertTrue(sent.contains("recordNote"), "复核者点名的字段必须原样带到下一轮");
        assertTrue(sent.contains("updateById"), "复核者点名的调用必须原样带到下一轮");
        assertTrue(sent.contains("上一轮复核没有通过"), "要明确这是复核打回来的，不是新需求");
        assertTrue(sent.contains("不要从头重做"),
                "不写这一句，换将后的 Agent 会把上一轮做对的部分也推翻重写");
    }

    @Test
    @DisplayName("复核意见是空白：等同于没有意见")
    void blankFeedbackIsNoFeedback() {
        TaskStep s = step("改一下导出");
        assertSame("改一下导出", TaskDispatcher.stepPrompt(task(""), s));
        assertSame("改一下导出", TaskDispatcher.stepPrompt(task("   \n\t "), s));
    }

    @Test
    @DisplayName("步骤描述是空：也要能拼出可读的话，不能拼出 null")
    void missingDescriptionDoesNotLeakNull() {
        String sent = TaskDispatcher.stepPrompt(task("接口返回码不对"), step(null));

        assertFalse(sent.contains("null"), "拼接里出现 null 会被 Agent 当成真的字段名");
        assertTrue(sent.contains("接口返回码不对"));
    }
}
