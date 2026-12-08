package com.aihub.task.service;

import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import com.aihub.task.entity.HubTask;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 同一句话在窗口内重复提交时，不再开第二个任务。
 *
 * <p>这条来自一次真实事故：用户在微信里发了一张审批弹窗的截图，补一句
 * "告诉那个工单是要改这个弹窗中的"，又问了句"当前代码改动在哪个分支"。
 * 三句话落成了三个任务 —— 前两个做的事完全一样（两棵提交树的 tree hash
 * 相同），第三个根本不需要开任务。用户的评价是"开工单太频繁了"。
 *
 * <p>为什么 requestId 幂等挡不住：那个键在 ChannelTaskRouter 里是
 * {@code wx-<会话>-<毫秒时间戳>}，人再发一遍时间戳必然不同。
 *
 * <p>这里刻意只做"去掉空白与标点后一字不差"的判定，不做语义相似度 ——
 * 误拦一次的代价是话说了没被听见，比漏拦一次（多一个任务）严重得多。
 */
class TaskDuplicateRequirementTest {

    private HubTaskMapper taskMapper;
    private TaskService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SettingReader> readerProvider = mock(ObjectProvider.class);
        when(readerProvider.getIfAvailable()).thenReturn(SettingReader.NONE);
        service = new TaskService(
                taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class),
                readerProvider,
                null);
    }

    private TaskService.CreateRequest req(String requirement) {
        return new TaskService.CreateRequest("标题", requirement, null, null, null,
                null, 1L, 7L, "req-1", null);
    }

    private HubTask existing(String no, String requirement, String status) {
        HubTask t = new HubTask();
        t.setTaskNo(no);
        t.setRawRequirement(requirement);
        t.setStatus(status);
        return t;
    }

    @Test
    @DisplayName("同一项目里同样一句话，窗口内已派过就拒绝再开单")
    void rejectsIdenticalRequirementInWindow() {
        when(taskMapper.selectRecentByProject(eq(1L), any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of(existing("TASK-10135",
                        "pms项目中 首样测试审批中 判定结论如果选择合格则记录事项不必填，其他选项必填记录事项",
                        "QUEUED")));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.requireNoDuplicate(req(
                        "pms项目中 首样测试审批中 判定结论如果选择合格则记录事项不必填，其他选项必填记录事项")));

        assertEquals(ErrorCode.TASK_STATE_INVALID.getCode(), e.getCode());
        // 消息里必须带上已有的任务号与状态，否则用户不知道该去看哪一张
        assertTrue(e.getMessage().contains("TASK-10135"), e.getMessage());
        assertTrue(e.getMessage().contains("排队中"), e.getMessage());
    }

    @Test
    @DisplayName("只差空白和标点的同一句话也算重复")
    void ignoresWhitespaceAndPunctuation() {
        when(taskMapper.selectRecentByProject(eq(1L), any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of(existing("TASK-10136", "帮我看看PMS有没有bug", "RUNNING")));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.requireNoDuplicate(req("帮我看看 PMS 有没有 bug。")));
        assertTrue(e.getMessage().contains("TASK-10136"), e.getMessage());
    }

    @Test
    @DisplayName("换了一件事就照常放行")
    void allowsDifferentRequirement() {
        when(taskMapper.selectRecentByProject(eq(1L), any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of(existing("TASK-10135", "加个导出按钮", "SUCCESS")));

        assertDoesNotThrow(() -> service.requireNoDuplicate(req("把那个空指针修掉")));
    }

    @Test
    @DisplayName("窗口配成 0 就等于关掉这个检查")
    void zeroWindowDisablesCheck() {
        @SuppressWarnings("unchecked")
        ObjectProvider<SettingReader> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return SettingKeys.DUPLICATE_WINDOW_MINUTES.equals(key) ? 0 : fallback;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return fallback;
            }
        });
        TaskService svc = new TaskService(
                taskMapper,
                mock(TaskStepMapper.class),
                mock(TaskAgentMapper.class),
                mock(TaskLogMapper.class),
                mock(AgentRegistryMapper.class),
                mock(AgentCapabilityMapper.class),
                mock(AgentExecutionService.class),
                provider,
                null,
                null,
                null);

        assertDoesNotThrow(() -> svc.requireNoDuplicate(req("加个导出按钮")));
        // 关掉之后连库都不该查 —— 免得有人以为"查了但没拦"
        verify(taskMapper, never()).selectRecentByProject(anyLong(), any(), anyInt());
    }

    @Test
    @DisplayName("没有关联项目时不拦（没有「同一件事」的参照物）")
    void skipsWhenNoProject() {
        TaskService.CreateRequest noProject = new TaskService.CreateRequest(
                "标题", "随便什么", null, null, null, null, null, 7L, "req-2", null);
        assertDoesNotThrow(() -> service.requireNoDuplicate(noProject));
        verify(taskMapper, never()).selectRecentByProject(anyLong(), any(), anyInt());
    }

    @Test
    @DisplayName("归一化只抹空白与标点，不动正文")
    void normalizationKeepsContent() {
        assertEquals("看一下pms的构建命令",
                TaskService.normalizeRequirement("  看一下 PMS 的构建命令。 "));
        // 大小写也归一，但中文与英文单词本身不能被改写
        assertEquals("fixnullpointerinpms",
                TaskService.normalizeRequirement("Fix NullPointer in PMS"));
    }
}
