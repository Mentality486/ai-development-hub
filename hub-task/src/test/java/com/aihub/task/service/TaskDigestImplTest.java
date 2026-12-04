package com.aihub.task.service;

import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 提示词里的任务清单（体检 S5 的一部分）。
 *
 * <p>它补的是一个很具体的缺口：任务跑完，微信收到"TASK-10018 已完成"，
 * 但小明的 system prompt 里<b>一条任务都没有</b>。于是用户下一句问
 * "TASK-10018 改了什么"，它答「我这边没有 TASK-10018 的记录」——
 * 它没说谎，也没装傻：那条任务在它看到的世界里从未存在过。
 *
 * <p>这里盯的都是"这句话写进提示词以后，小明到底能不能答得上"：
 * <ol>
 *   <li>任务号在不在（用户靠它指代）；</li>
 *   <li>状态在不在（"改完了吗"）；</li>
 *   <li>失败原因在不在（"怎么没成"）；</li>
 *   <li>别人任务会不会串进来（越权）。</li>
 * </ol>
 */
class TaskDigestImplTest {

    private final HubTaskMapper taskMapper = mock(HubTaskMapper.class);
    private final HubProjectMapper projectMapper = mock(HubProjectMapper.class);
    private final TaskDigestImpl digest = new TaskDigestImpl(taskMapper, projectMapper);

    private HubTask task(Long id, String no, String status, String title, Long projectId, Long userId) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(no);
        t.setStatus(status);
        t.setTitle(title);
        t.setProjectId(projectId);
        t.setUserId(userId);
        t.setCreatedAt(LocalDateTime.now().minusMinutes(30));
        return t;
    }

    private HubProject project(Long id, String name) {
        HubProject p = new HubProject();
        p.setId(id);
        p.setName(name);
        return p;
    }

    @Test
    @DisplayName("进行中的任务要带任务号，否则用户说「那个」时对不上号")
    void runningTaskCarriesNoAndStatus() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(
                task(18L, "TASK-10018", TaskStatus.RUNNING, "给登录接口加参数校验", null, 5L)));

        String text = digest.digest(5L);

        assertTrue(text.contains("【正在跑的任务】"), "缺进行中分区：" + text);
        assertTrue(text.contains("TASK-10018"), "缺任务号：" + text);
        assertTrue(text.contains("执行中"), "缺中文状态：" + text);
        assertTrue(text.contains("给登录接口加参数校验"), "缺需求摘要：" + text);
    }

    @Test
    @DisplayName("失败任务必须带上原因 —— 否则小明只能说「失败了」")
    void failedTaskCarriesReason() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        HubTask failed = task(19L, "TASK-10019", TaskStatus.FAILED, "改 pms 启动类", null, 5L);
        failed.setErrorMessage("编译验收未通过：[ERROR] COMPILATION ERROR");
        failed.setFinishedAt(LocalDateTime.now().minusMinutes(5));
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(failed));

        String text = digest.digest(5L);

        assertTrue(text.contains("【最近结束的任务】"), "缺已结束分区：" + text);
        assertTrue(text.contains("原因："), "缺原因行：" + text);
        assertTrue(text.contains("COMPILATION ERROR"), "原因被吞了：" + text);
    }

    @Test
    @DisplayName("成功任务带结果摘要，没有摘要就退回改动统计")
    void successTaskFallsBackToDiffStat() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        HubTask ok = task(20L, "TASK-10020", TaskStatus.SUCCESS, "加一个用户页", null, 5L);
        ok.setDiffStat("改动文件 3 个");
        ok.setFinishedAt(LocalDateTime.now().minusHours(2));
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(ok));

        String text = digest.digest(5L);

        assertTrue(text.contains("结果：改动文件 3 个"), "结果行缺失：" + text);
    }

    @Test
    @DisplayName("按用户裁剪：别人的任务不能进提示词（任务需求原文是敏感内容）")
    void otherUsersTasksAreFiltered() {
        when(taskMapper.selectInFlight()).thenReturn(List.of(
                task(99L, "TASK-10099", TaskStatus.RUNNING, "别人的私活", null, 7L)));
        when(taskMapper.selectRecentForUser(eq(5L), anyInt())).thenReturn(List.of(
                task(18L, "TASK-10018", TaskStatus.RUNNING, "我的活", null, 5L)));

        String text = digest.digest(5L);

        assertTrue(text.contains("TASK-10018"), "自己的任务被漏了：" + text);
        assertFalse(text.contains("TASK-10099"), "把别人的任务写进了我的提示词：" + text);
        assertFalse(text.contains("别人的私活"), "泄露了别人的需求原文：" + text);
    }

    @Test
    @DisplayName("没有 userId（代表整个中枢的入口）时不裁剪，全量可见")
    void nullUserSeesAll() {
        when(taskMapper.selectRecent(anyInt())).thenReturn(List.of(
                task(18L, "TASK-10018", TaskStatus.RUNNING, "某人的活", null, 7L)));
        when(taskMapper.selectInFlight()).thenReturn(List.of());

        String text = digest.digest(null);

        assertTrue(text.contains("TASK-10018"), "全量视图反而看不到：" + text);
        // 走的是不带用户维度的查询，不是"带上 null 再过滤"
        verify(taskMapper).selectRecent(anyInt());
        verify(taskMapper, never()).selectRecentForUser(anyLong(), anyInt());
    }

    @Test
    @DisplayName("跑很久的任务不在「最近 N 条」里，也要补进来")
    void longRunningTaskIsRescuedFromInFlight() {
        // 最近一批全是刚结束的短任务，长任务被挤出去了
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(
                task(30L, "TASK-10030", TaskStatus.SUCCESS, "刚刚的小活", null, 5L)));
        when(taskMapper.selectInFlight()).thenReturn(List.of(
                task(1L, "TASK-10001", TaskStatus.RUNNING, "跑了三天的长任务", null, 5L)));

        String text = digest.digest(5L);

        // 这恰恰是用户最想问的那一条："它怎么还没完"
        assertTrue(text.contains("TASK-10001"), "长任务没补进来：" + text);
        assertTrue(text.contains("跑了三天的长任务"));
    }

    @Test
    @DisplayName("同一任务既在最近一批又在在飞列表里，不能出现两次")
    void noDuplicateWhenBothSourcesOverlap() {
        HubTask same = task(18L, "TASK-10018", TaskStatus.RUNNING, "重复的那条", null, 5L);
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(same));
        when(taskMapper.selectInFlight()).thenReturn(List.of(same));

        String text = digest.digest(5L);

        int first = text.indexOf("TASK-10018");
        int second = text.indexOf("TASK-10018", first + 1);
        assertTrue(first >= 0, "任务号没出现");
        assertTrue(second < 0, "同一条任务在提示词里出现了两次");
    }

    @Test
    @DisplayName("项目名要翻译出来 —— 提示词里写「项目 #3」模型对不上号")
    void projectIdIsTranslatedToName() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(
                task(18L, "TASK-10018", TaskStatus.RUNNING, "改订单模块", 3L, 5L)));
        when(projectMapper.selectAll()).thenReturn(List.of(project(3L, "明景 PMS")));

        String text = digest.digest(5L);

        assertTrue(text.contains("明景 PMS"), "项目名没翻译：" + text);
        assertFalse(text.contains("项目 #3"), "还在用裸 id：" + text);
    }

    @Test
    @DisplayName("项目查不到就退回编号，不能因为取名失败把整段清单弄没")
    void projectLookupFailureKeepsListing() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(
                task(18L, "TASK-10018", TaskStatus.RUNNING, "改订单模块", 3L, 5L)));
        when(projectMapper.selectAll()).thenThrow(new RuntimeException("项目表挂了"));

        String text = digest.digest(5L);

        assertTrue(text.contains("TASK-10018"), "好不容易读到的任务被连累丢了：" + text);
        assertTrue(text.contains("项目 #3"), "应当退回编号：" + text);
    }

    @Test
    @DisplayName("一条任务都没有时返回空串，不输出空标题")
    void emptyWhenNoTasks() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of());

        assertTrue(digest.digest(5L).isEmpty());
    }

    @Test
    @DisplayName("查库失败返回空串而不是抛异常 —— 看不了任务不该让对话不可用")
    void dbFailureDegradesToEmpty() {
        when(taskMapper.selectRecentForUser(anyLong(), anyInt()))
                .thenThrow(new RuntimeException("库挂了"));

        assertTrue(digest.digest(5L).isEmpty());
    }

    @Test
    @DisplayName("取在飞任务失败时退回只用最近一批，而不是整体失败")
    void inFlightFailureDegradesGracefully() {
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(
                task(30L, "TASK-10030", TaskStatus.SUCCESS, "刚完成的小活", null, 5L)));
        when(taskMapper.selectInFlight()).thenThrow(new RuntimeException("桩件没有这个方法"));

        String text = digest.digest(5L);

        assertTrue(text.contains("TASK-10030"), "最近一批也丢了：" + text);
    }

    @Test
    @DisplayName("需求过长要截断 —— 一整段需求会把提示词吃光")
    void longRequirementIsAbbreviated() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        HubTask t = task(18L, "TASK-10018", TaskStatus.RUNNING,
                "帮我在 mgiot-pms 的 pms-server 里找一个启动类".repeat(6), null, 5L);
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(t));

        String text = digest.digest(5L);

        assertTrue(text.contains("…"), "没有截断标记");
        // 单行长度必须受控：没有截断的话这里会远超 100
        String line = text.lines().filter(l -> l.contains("TASK-10018")).findFirst().orElse("");
        assertTrue(line.length() < 140, "单行太长：" + line.length());
    }

    @Test
    @DisplayName("时间要说成「多久以前」，不能写绝对时间戳")
    void timeIsRelative() {
        when(taskMapper.selectInFlight()).thenReturn(List.of());
        HubTask t = task(18L, "TASK-10018", TaskStatus.RUNNING, "改订单模块", null, 5L);
        t.setStartedAt(LocalDateTime.now().minusHours(3));
        when(taskMapper.selectRecentForUser(anyLong(), anyInt())).thenReturn(List.of(t));

        String text = digest.digest(5L);

        assertTrue(text.contains("3 小时前"), "相对时间没写出来：" + text);
        // 模型对"现在几点"没有可靠认知，绝对时间戳它会拿去乱减
        assertFalse(text.matches("(?s).*\\d{4}-\\d{2}-\\d{2}.*"), "出现了绝对时间戳");
    }
}
