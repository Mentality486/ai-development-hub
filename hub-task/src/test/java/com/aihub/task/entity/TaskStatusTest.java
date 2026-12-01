package com.aihub.task.entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 状态机与类型推断。 */
class TaskStatusTest {

    @Test
    void 终态不能再往前推进() {
        assertFalse(TaskStatus.canTransition(TaskStatus.SUCCESS, TaskStatus.RUNNING));
        assertFalse(TaskStatus.canTransition(TaskStatus.CANCELLED, TaskStatus.RUNNING));
        assertFalse(TaskStatus.canTransition(TaskStatus.SUCCESS, TaskStatus.QUEUED));
        assertTrue(TaskStatus.terminal(TaskStatus.SUCCESS));
        assertTrue(TaskStatus.terminal(TaskStatus.FAILED));
        assertTrue(TaskStatus.terminal(TaskStatus.CANCELLED));
    }

    @Test
    void 失败的任务可以重试回队列() {
        // 这条是实测补上的：最初状态机把 FAILED 当纯终态，于是 TaskService.retry()
        // 里 transition(QUEUED) 必然抛"非法状态迁移：失败 → 排队中"——
        // 需求明确要求的"任务重试"功能实际上从来就不可能成功。
        assertTrue(TaskStatus.canTransition(TaskStatus.FAILED, TaskStatus.QUEUED));
        assertTrue(TaskStatus.retryable(TaskStatus.FAILED));
        // 但重试不等于状态可以乱跳，只能回队列
        assertFalse(TaskStatus.canTransition(TaskStatus.FAILED, TaskStatus.RUNNING));
        assertFalse(TaskStatus.canTransition(TaskStatus.FAILED, TaskStatus.SUCCESS));
    }

    @Test
    void 只有失败的任务可重试() {
        assertTrue(TaskStatus.retryable(TaskStatus.FAILED));
        assertFalse(TaskStatus.retryable(TaskStatus.SUCCESS), "已成功的不该重做");
        assertFalse(TaskStatus.retryable(TaskStatus.CANCELLED), "用户主动取消的不该被覆盖");
        assertFalse(TaskStatus.retryable(TaskStatus.RUNNING));
    }

    @Test
    void 正常主流程可以走通() {
        assertTrue(TaskStatus.canTransition(TaskStatus.CREATED, TaskStatus.ANALYZING));
        assertTrue(TaskStatus.canTransition(TaskStatus.ANALYZING, TaskStatus.QUEUED));
        assertTrue(TaskStatus.canTransition(TaskStatus.QUEUED, TaskStatus.RUNNING));
        assertTrue(TaskStatus.canTransition(TaskStatus.RUNNING, TaskStatus.VERIFYING));
        assertTrue(TaskStatus.canTransition(TaskStatus.VERIFYING, TaskStatus.SUCCESS));
    }

    @Test
    void 不允许跳级() {
        // 需求里"分析完才排期"，跳过 ANALYZING 直接排队不算错，
        // 但 CREATED 直接 SUCCESS 一定是错的（没执行就成功）
        assertFalse(TaskStatus.canTransition(TaskStatus.CREATED, TaskStatus.SUCCESS));
        assertFalse(TaskStatus.canTransition(TaskStatus.QUEUED, TaskStatus.SUCCESS));
        assertFalse(TaskStatus.canTransition(TaskStatus.WAITING_APPROVAL, TaskStatus.RUNNING));
    }

    @Test
    void 自迁移允许_便于重复上报() {
        assertTrue(TaskStatus.canTransition(TaskStatus.RUNNING, TaskStatus.RUNNING));
    }

    @Test
    void 暂停后可恢复到队列() {
        assertTrue(TaskStatus.canTransition(TaskStatus.PAUSED, TaskStatus.QUEUED));
        assertTrue(TaskStatus.canTransition(TaskStatus.RUNNING, TaskStatus.PAUSED));
        assertTrue(TaskStatus.canTransition(TaskStatus.QUEUED, TaskStatus.PAUSED));
    }

    @Test
    void 十个状态都有中文标签且互不相同() {
        List<String> all = List.of(TaskStatus.CREATED, TaskStatus.ANALYZING,
                TaskStatus.WAITING_APPROVAL, TaskStatus.QUEUED, TaskStatus.RUNNING,
                TaskStatus.VERIFYING, TaskStatus.SUCCESS, TaskStatus.FAILED,
                TaskStatus.CANCELLED, TaskStatus.PAUSED);
        assertEquals(10, all.size());
        List<String> labels = all.stream().map(TaskStatus::label).distinct().toList();
        assertEquals(10, labels.size(), "每个状态都要有唯一的中文说明");
    }

    @Test
    void 只有排队中才可被调度取走() {
        assertTrue(TaskStatus.runnable(TaskStatus.QUEUED));
        assertFalse(TaskStatus.runnable(TaskStatus.RUNNING));
        assertFalse(TaskStatus.runnable(TaskStatus.PAUSED));
        assertFalse(TaskStatus.runnable(TaskStatus.SUCCESS));
    }

    @Test
    void 类型推断命中关键词() {
        assertEquals(TaskType.BUG_FIX, TaskType.infer("帮我修复这个空指针报错"));
        assertEquals(TaskType.CODE_CHANGE, TaskType.infer("新增一个导出接口"));
        assertEquals(TaskType.CODE_REVIEW, TaskType.infer("审查一下这段代码"));
        assertEquals(TaskType.TESTING, TaskType.infer("补充单元测试"));
        assertEquals(TaskType.ANALYSIS, TaskType.infer("分析这个模块的架构"));
        assertEquals(TaskType.OTHER, TaskType.infer("你好"));
    }

    @Test
    void 类型映射到存在的能力码() {
        // 能力码必须与 V2 里插入的十个码之一完全一致，否则匹配分会全落空
        List<String> known = List.of("JAVA_DEV", "SPRING_BOOT", "REFACTOR", "CODE_READ",
                "BUGFIX", "ARCH_ANALYSIS", "CODE_REVIEW", "TESTING", "MULTI_MODEL", "AUX_DEV");
        for (String type : List.of(TaskType.CODE_CHANGE, TaskType.BUG_FIX, TaskType.CODE_REVIEW,
                TaskType.TESTING, TaskType.ANALYSIS, TaskType.DOCUMENT, TaskType.OTHER)) {
            assertTrue(known.contains(TaskType.capabilityOf(type)),
                    type + " 映射到了未知能力码 " + TaskType.capabilityOf(type));
        }
    }

    @Test
    void 复杂度按是否要拆步判断() {
        assertEquals(TaskType.SIMPLE, TaskType.inferComplexity("把 A.java 里的方法名改一下"));
        assertEquals(TaskType.COMPLEX, TaskType.inferComplexity("重构整个项目的服务层，并且补充测试"));
    }
}
