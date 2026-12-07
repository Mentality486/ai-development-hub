package com.aihub.task.service;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aihub.common.SettingReader;
import com.aihub.common.WorktreeRemover;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.mapper.HubTaskMapper;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotationUtils;

/**
 * 回收器「饥饿」的回归守卫。
 *
 * <p>这两条盯的不是"能不能删成功"，而是两个真出过问题的地方：
 * <ul>
 *   <li><b>候选集必须自带"有本地提交"这个条件</b>。"有没有提交"原本写在循环体里，
 *       于是最老的那 5 个没有提交的任务每轮占满 {@code LIMIT 5} 名额、每轮被跳过，
 *       后面的任务永远轮不到。实测 TASK-10115 就这样饿了 40 分钟：回收器每小时
 *       都在跑、每小时都空转，日志里连一句"回收了"都没有 —— 看上去像定时任务
 *       没生效，实际是取数条件写错了。这条缺陷长在 SQL 里，只测 {@code recycleOne()}
 *       永远测不到（它只会一直返回 false，测试看到的是"没删"，看不出"轮不到"）。</li>
 *   <li><b>跳过时不许写任务日志</b>。同一批任务每轮都命中，写进 {@code hub_task_log}
 *       就是每小时一条重复的话，把真正有用的记录埋掉（实测已积了十几条）。</li>
 * </ul>
 */
class WorktreeRecyclerStarvationTest {

    private HubTaskMapper taskMapper;
    private HubProjectMapper projectMapper;
    private WorktreeRemover remover;
    private TaskDeliveryService delivery;
    private TaskService taskService;
    private WorktreeRecycler recycler;

    @BeforeEach
    void setUp() {
        taskMapper = mock(HubTaskMapper.class);
        projectMapper = mock(HubProjectMapper.class);
        remover = mock(WorktreeRemover.class);
        delivery = mock(TaskDeliveryService.class);
        taskService = mock(TaskService.class);
        recycler = new WorktreeRecycler(taskMapper, projectMapper,
                provider(remover), provider(delivery), provider((SettingReader) null), taskService);
    }

    @Test
    void candidateQueryItselfRequiresACommit() {
        Select select = AnnotationUtils.findAnnotation(
                findMethod(HubTaskMapper.class, "selectRecyclableWorktrees"), Select.class);
        assertNotNull(select, "selectRecyclableWorktrees 必须带 @Select");
        String sql = String.join(" ", select.value()).toLowerCase();

        assertTrue(sql.contains("hub_task_delivery"),
                "候选集必须联查交付物表，否则'有没有提交'又回到循环体里判断，"
                        + "没有提交的任务会占满 LIMIT 名额把后面的饿死：\n" + sql);
        assertTrue(sql.contains("commit_sha"),
                "候选集必须筛 commit_sha：\n" + sql);
        assertTrue(sql.contains("worktree_cleaned_at"),
                "候选集必须排除已回收的，否则每轮重复删同一个：\n" + sql);
        assertTrue(sql.contains("limit"),
                "候选集必须有 LIMIT（一轮不能把所有工作区都删了）：\n" + sql);
    }

    @Test
    void candidateQueriesExcludeTasksThatCanNeverBeRecycled() {
        // 两条查询都必须把"一定会被拒"的任务挡在取数之前。
        //
        // 这条是本轮真踩出来的：我给第二条腿写的查询只筛了 commit_sha，
        // 而库里最老的 11 个任务 project_id 是 NULL（早期还没项目概念时建的），
        // 按 finished_at 升序一取，5 个名额全被它们占住 —— recycleOne 每次都
        // 在 projectMapper.selectById(null) 那一步 return false，于是一个都删不掉。
        //
        // 这和 TASK-10115 饿了 40 分钟是同一个病：把"这行一定会被跳过"的条件
        // 留在循环体里，而不是写进取数条件。写测试时才发现两条查询都得管住它。
        for (String name : new String[]{"selectRecyclableWorktrees",
                "selectRecyclableWorktreesWithoutCommit"}) {
            Select select = AnnotationUtils.findAnnotation(findMethod(HubTaskMapper.class, name),
                    Select.class);
            assertNotNull(select, name + " 必须带 @Select");
            String sql = String.join(" ", select.value()).toLowerCase();

            assertTrue(sql.contains("project_id is not null"),
                    name + " 必须排掉没有项目的任务 —— 没有项目就没有主仓库，"
                            + "回收要走 git worktree remove，只能整行跳过，"
                            + "留在候选集里就是占着名额空转：\n" + sql);
            assertTrue(sql.contains("hub_project") && sql.contains("local_path"),
                    name + " 必须确认项目真的有 local_path，否则回收时才发现没路径可用：\n" + sql);
            assertTrue(sql.contains("like") && sql.contains("#{root}"),
                    name + " 必须只取托管根下面的路径，否则非托管目录占着名额：\n" + sql);
        }
    }

    @Test
    void secondQueryMustExplicitlyExcludeCommits() {
        // 后补的"没有提交"那条腿必须真的只捞没有提交的。
        //
        // 为什么单独一条用例盯它：两条查询是"各占各的名额"这个设计的关键。
        // 如果第二条查询漏写 NOT EXISTS，它就会把有提交的任务也捞进来，
        // 同一批任务在两处各占一次名额 —— 等于 BATCH 被悄悄改成 10，
        // 而且某天有人删掉第一条查询时不会有人发现（两条看起来差不多）。
        Select select = AnnotationUtils.findAnnotation(
                findMethod(HubTaskMapper.class, "selectRecyclableWorktreesWithoutCommit"),
                Select.class);
        assertNotNull(select, "selectRecyclableWorktreesWithoutCommit 必须带 @Select");
        String sql = String.join(" ", select.value()).toLowerCase();

        assertTrue(sql.contains("not exists") && sql.contains("hub_task_delivery"),
                "第二条查询必须把'交付物表里有提交'的排除掉，否则两条查询会捞到同一批任务：\n"
                        + sql);
        assertTrue(sql.contains("commit_sha is null"),
                "第二条查询的判据是 commit_sha 为空：\n" + sql);
        assertTrue(sql.contains("worktree_cleaned_at") && sql.contains("limit"),
                "第二条查询同样要排除已回收、并且带 LIMIT：\n" + sql);
        assertTrue(sql.contains("'success'") && sql.contains("'failed'")
                        && sql.contains("'cancelled'"),
                "两条查询都只能碰终态任务 —— 把 RUNNING 的工作区删掉等于让下一步在空目录里跑：\n"
                        + sql);
    }

    @Test
    void skippingAnIneligibleTaskWritesNoTaskLog() {
        when(taskMapper.selectRecyclableWorktrees(any(LocalDateTime.class), anyString(), anyInt()))
                .thenReturn(List.of(task(9L, "TASK-9", "/home/wangchong/ai-hub/worktrees/aaa")));
        when(remover.managed(any())).thenReturn(true);
        when(delivery.of(9L)).thenReturn(null);

        int done = recycler.recycle();

        assertTrue(done == 0, "没有提交就不该回收");
        verify(remover, never()).remove(anyString(), anyString(), anyBoolean());
        // 关键断言：跳过时不许往任务日志里写，否则每小时一条同样的噪音。
        // TaskService 有两个 log 重载（3 参与 4 参），两个都要断言 ——
        // 只断言 4 参那个时，写 3 参的缺陷代码照样能溜过去（这里真溜过一次）。
        verify(taskService, never()).log(anyLong(), anyString(), anyString());
        verify(taskService, never()).log(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void ineligibleTaskDoesNotBlockLaterOneInSameBatch() {
        // 饥饿的另一面：同一轮里，前面那条不可回收的不能挡住后面这条。
        when(taskMapper.selectRecyclableWorktrees(any(LocalDateTime.class), anyString(), anyInt()))
                .thenReturn(List.of(
                        task(9L, "TASK-9", "/home/wangchong/ai-hub/worktrees/aaa"),
                        task(10L, "TASK-10", "/home/wangchong/ai-hub/worktrees/bbb")));
        when(remover.managed(any())).thenReturn(true);
        when(delivery.of(9L)).thenReturn(null);
        TaskDelivery withCommit = new TaskDelivery();
        withCommit.setCommitSha("017d3ac5b92420168fd2c812efb7abaa63d7229f");
        when(delivery.of(10L)).thenReturn(withCommit);
        HubProject p = new HubProject();
        p.setLocalPath("/home/wangchong/projects/mgiot-pms");
        when(projectMapper.selectById(anyLong())).thenReturn(p);

        int done = recycler.recycle();

        assertTrue(done == 1, "同一轮里可回收的那条必须真的被删掉");
        // 用目录名而不是任务号：拿 TASK-10 去删删不到，git 报 "not a working tree"
        verify(remover).remove("/home/wangchong/projects/mgiot-pms", "bbb", true);
        verify(remover, never()).remove(anyString(), eq("TASK-10"), anyBoolean());
        ArgumentCaptor<LocalDateTime> cap = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(taskMapper).setWorktreeCleanedAt(eq(10L), cap.capture());
        assertNotNull(cap.getValue(), "回收成功后必须落 worktree_cleaned_at，否则下一轮又删一次");
    }

    private static HubTask task(Long id, String taskNo, String path) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo(taskNo);
        t.setWorktreePath(path);
        t.setBranchName("task/" + taskNo);
        t.setProjectId(1L);
        return t;
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Method m : type.getMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError("找不到方法 " + name);
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }
        };
    }
}
