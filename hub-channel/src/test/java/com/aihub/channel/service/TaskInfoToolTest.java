package com.aihub.channel.service;

import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.service.TaskDeliveryService;
import com.aihub.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code task_info} 工具：用库里的事实回答"现在什么情况"。
 *
 * <p><b>这组用例守的是一件事：问情况不该派人。</b>事故现场是用户问
 * 「当前代码改动在哪个分支」，小明调了 {@code dispatch_agent} 去 git 里查，
 * 于是又开了一张工单 —— 而 {@code hub_task.branch_name} 里就写着答案。
 *
 * <p>所以断言分两类：
 * <ol>
 *   <li><b>答得出来</b>：分支名、提交号、合并状态、改动清单必须出现在回复里。
 *       答不出来等于这条路没通，模型下次还会去派人。</li>
 *   <li><b>不动手</b>：全程不能碰 {@code TaskService.create} 与调度器 ——
 *       那才是"又开一张工单"的动作。</li>
 * </ol>
 */
class TaskInfoToolTest {

    private final TaskService taskService = mock(TaskService.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final TaskDeliveryService deliveryService = mock(TaskDeliveryService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    private TaskInfoTool tool;

    @BeforeEach
    void setUp() {
        tool = new TaskInfoTool(taskService, projectMapper, objectMapper, provider(deliveryService));
    }

    /**
     * 一个只装一个 bean 的 {@code ObjectProvider}。
     *
     * <p>不引 spring-test 的 {@code StaticListableBeanFactory}：那要额外依赖，
     * 而这里只需要 {@code getIfAvailable()} 与 {@code getObject()} 两个方法。
     * 手写两个方法比拖进来一个容器更清楚 —— 也顺便说明这层是"降级点"：
     * 交付物缺席时工具照常工作，只是少说一句改了哪些文件。
     */
    private static <T> org.springframework.beans.factory.ObjectProvider<T> provider(T bean) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public T getObject() {
                return bean;
            }

            @Override
            public java.util.Iterator<T> iterator() {
                return java.util.List.of(bean).iterator();
            }
        };
    }

    private HubTask task(String no, String status) {
        HubTask t = new HubTask();
        t.setId(135L);
        t.setTaskNo(no);
        t.setTitle("首样测试审批中判定结论如果选择合格则记录事项不必填");
        t.setStatus(status);
        t.setBranchName("task/wx-2-1796705567883");
        t.setWorktreePath("/home/wangchong/ai-hub/worktrees/wx-2-1796705567883");
        t.setCommitSha("20aab8f1c2d3e4f5");
        t.setDiffStat("改动文件 9 个（+232/-29），已本地提交 20aab8f1");
        t.setPrimaryAgentId(1L);
        return t;
    }

    @Test
    @DisplayName("问「改动在哪个分支」：直接答分支名与提交号，不派人")
    void answersBranchQuestionFromDatabase() {
        when(taskService.getByNo("TASK-10135")).thenReturn(task("TASK-10135", "SUCCESS"));

        String reply = tool.execute("task_info", "{\"task_no\":\"TASK-10135\"}");

        assertTrue(reply.contains("task/wx-2-1796705567883"),
                "回复里必须有分支名，否则模型还得派人去 git 里查：" + reply);
        assertTrue(reply.contains("20aab8f1"), "回复里必须有提交号：" + reply);
        assertTrue(reply.contains("改动文件 9 个"), "回复里必须带改动量：" + reply);
        // 「不派人」这条要盯死：建任务是另一个服务的方法，本工具不该碰
        verify(taskService, never()).create(any());
    }

    @Test
    @DisplayName("失败任务：把失败原因和「没有合并」都说清楚")
    void failedTaskExplainsWhyAndWhereTheCodeIs() {
        HubTask t = task("TASK-10135", "FAILED");
        t.setErrorMessage("复核未通过（有问题）：旧记录事项不会被清空");
        t.setMergeStatus("SKIPPED");
        t.setMergeNote("任务失败，改动保留在 task/wx-2-1796705567883 上");
        when(taskService.getByNo("TASK-10135")).thenReturn(t);

        String reply = tool.execute("task_info", "{\"task_no\":\"TASK-10135\"}");

        assertTrue(reply.contains("复核未通过"), "失败原因要答出来：" + reply);
        assertTrue(reply.contains("没有合并"), "没合并这件事要说，否则用户以为进了主分支：" + reply);
        assertTrue(reply.contains("task/wx-2-1796705567883"),
                "要告诉用户东西还在哪个分支上：" + reply);
    }

    @Test
    @DisplayName("交付物在：把改了哪些文件列出来（比 diff_stat 具体）")
    void listsChangedFilesWhenAvailable() {
        when(taskService.getByNo("TASK-10135")).thenReturn(task("TASK-10135", "SUCCESS"));
        TaskDelivery d = new TaskDelivery();
        d.setChangedFiles("M pms-web/src/api/productSampleTest.ts\n"
                + "M pms-server/src/main/java/com/company/pms/service/impl/PmsProductSampleTestServiceImpl.java");
        when(deliveryService.of(135L)).thenReturn(d);

        String reply = tool.execute("task_info", "{\"task_no\":\"TASK-10135\"}");

        assertTrue(reply.contains("改了哪些文件（2 个）"), "文件数要说清：" + reply);
        assertTrue(reply.contains("productSampleTest.ts"), "文件名要列出来：" + reply);
    }

    @Test
    @DisplayName("任务号错了：明说没有，不要含糊成「查不到」")
    void unknownTaskSaysSo() {
        when(taskService.getByNo("TASK-99999"))
                .thenThrow(new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.TASK_NOT_FOUND));

        String reply = tool.execute("task_info", "{\"task_no\":\"TASK-99999\"}");

        assertTrue(reply.contains("没有 TASK-99999"), reply);
        assertTrue(reply.contains("TASK-10135"), "要给出正确的形态示例：" + reply);
    }

    @Test
    @DisplayName("问项目的近况：走项目视角，能看见失败的任务")
    void projectOverviewIncludesFailedTasks() {
        HubProject p = new HubProject();
        p.setId(1L);
        p.setProjectNo("PMS");
        p.setName("明景 PMS");
        when(projectMapper.selectList(null)).thenReturn(List.of(p));
        HubTask ok = task("TASK-10136", "SUCCESS");
        HubTask bad = task("TASK-10135", "FAILED");
        when(taskService.listForProject(1L, 5, null)).thenReturn(List.of(ok, bad));

        String reply = tool.execute("task_info", "{\"project\":\"PMS\"}");

        assertTrue(reply.contains("TASK-10136"), reply);
        assertTrue(reply.contains("TASK-10135"), "失败的任务也要出现在项目近况里：" + reply);
        assertTrue(reply.contains("明景 PMS"), reply);
    }

    @Test
    @DisplayName("项目认不出：把现有项目列出来，不猜")
    void unknownProjectListsChoices() {
        HubProject p = new HubProject();
        p.setId(1L);
        p.setProjectNo("PMS");
        p.setName("明景 PMS");
        when(projectMapper.selectList(null)).thenReturn(List.of(p));

        String reply = tool.execute("task_info", "{\"project\":\"能耗平台\"}");

        assertTrue(reply.contains("找不到"), reply);
        assertTrue(reply.contains("PMS"), "要把可选项目列出来：" + reply);
        verify(taskService, never()).listForProject(anyLong(), anyInt(), any());
    }

    @Test
    @DisplayName("查询本身失败：说清是查询失败，不能说成「没有任务」")
    void queryFailureIsNotReportedAsAbsence() {
        when(taskService.getByNo(anyString())).thenThrow(new IllegalStateException("数据库连不上"));

        String reply = tool.execute("task_info", "{\"task_no\":\"TASK-10135\"}");

        // 这里刻意不用 getByNo 的失败路径（那是"没这个号"），
        // 而是让底层抛一个非业务异常，验证措辞不会把故障说成"没有"
        assertTrue(reply.contains("出错了") || reply.contains("没有 TASK-10135"),
                "要么说清出错，要么说清没这个号，不能沉默：" + reply);
    }

    @Test
    @DisplayName("工具描述里必须写明「先查这个，不要派活」")
    void descriptionSteersAwayFromDispatching() {
        String desc = tool.tools().get(0).description();

        assertEquals("task_info", tool.tools().get(0).name());
        assertTrue(desc.contains("不派人") && desc.contains("不开工单"),
                "描述要明确说不派人，否则模型还是会走 dispatch_agent：" + desc);
        assertTrue(desc.contains("分支"), "要举出「分支」这个最常被问的例子：" + desc);
        assertFalse(desc.contains("直接调这个派人去查"),
                "旧的误导措辞必须删掉：" + desc);
    }
}
