package com.aihub.task.dispatch;

import com.aihub.task.entity.TaskType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 拆解规则：简单任务不拆，复杂任务串起来，且每条 prompt 都带三条硬约束。 */
class TaskPlannerTest {

    @Test
    void 简单任务只拆一步() {
        List<TaskPlanner.PlannedStep> steps =
                TaskPlanner.plan(TaskType.CODE_CHANGE, TaskType.SIMPLE, "改个方法名");
        assertEquals(1, steps.size());
        assertNull(steps.get(0).dependsOn());
    }

    @Test
    void 中等任务是实施加自检两步且第二步依赖第一步() {
        List<TaskPlanner.PlannedStep> steps =
                TaskPlanner.plan(TaskType.CODE_CHANGE, TaskType.MEDIUM, "新增导出接口并确保能编译");
        assertEquals(2, steps.size());
        assertNull(steps.get(0).dependsOn());
        assertEquals("1", steps.get(1).dependsOn());
        assertTrue(steps.get(1).description().contains("编译"));
    }

    @Test
    void 复杂任务三步串行_先分析再改再验证() {
        List<TaskPlanner.PlannedStep> steps =
                TaskPlanner.plan(TaskType.CODE_CHANGE, TaskType.COMPLEX, "重构服务层");
        assertEquals(3, steps.size());
        assertEquals("分析现状", steps.get(0).title());
        assertTrue(steps.get(0).description().contains("不要修改"));
        assertEquals("1", steps.get(1).dependsOn());
        assertEquals("2", steps.get(2).dependsOn());
    }

    @Test
    void 每条prompt都带三条硬约束() {
        for (String complexity : List.of(TaskType.SIMPLE, TaskType.MEDIUM, TaskType.COMPLEX)) {
            for (TaskPlanner.PlannedStep s :
                    TaskPlanner.plan(TaskType.CODE_CHANGE, complexity, "随便改点什么")) {
                if (s.description().contains("不要修改任何文件")) {
                    continue; // 纯分析步骤不需要"只改必要文件"这条
                }
                assertTrue(s.description().contains("只修改完成本需求所必需的文件"),
                        complexity + " 的第 " + s.seq() + " 步缺少边界约束");
                assertTrue(s.description().contains("必须自己验证能编译"),
                        complexity + " 的第 " + s.seq() + " 步缺少自验证约束");
                assertTrue(s.description().contains("不要臆造"),
                        complexity + " 的第 " + s.seq() + " 步缺少防臆造约束");
            }
        }
    }

    @Test
    void 原始需求一字不改地进入prompt() {
        String req = "把 App.java 的 greet() 改成返回 hello";
        List<TaskPlanner.PlannedStep> steps =
                TaskPlanner.plan(TaskType.CODE_CHANGE, TaskType.SIMPLE, req);
        assertTrue(steps.get(0).description().contains(req));
    }

    @Test
    void 依赖关系只会指向更小的seq() {
        for (String complexity : List.of(TaskType.SIMPLE, TaskType.MEDIUM, TaskType.COMPLEX)) {
            for (TaskPlanner.PlannedStep s :
                    TaskPlanner.plan(TaskType.BUG_FIX, complexity, "修复登录失败")) {
                if (s.dependsOn() == null) {
                    continue;
                }
                for (String dep : s.dependsOn().split(",")) {
                    assertTrue(Integer.parseInt(dep.trim()) < s.seq(),
                            "依赖必须指向更早的步骤，否则会死锁");
                }
            }
        }
    }
}
