package com.aihub.task.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aihub.common.WorktreeRemover;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.mapper.HubTaskMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 工作区回收的边界测试。
 *
 * <p>这个类会删磁盘上的东西，所以每一条用例的重点都是<b>什么时候不许删</b>，
 * 而不是"什么时候能删"。项目里那条教训在这里格外贴切：
 * 一个抓不到目标缺陷的守卫比没有守卫更糟 —— 而一个会在错的时候动手的清理器，
 * 比没有清理器糟得多。
 */
class WorktreeRecyclerTest {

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
                provider(remover), provider(delivery), provider(null), taskService);
    }

    @Test
    void refusesPathOutsideManagedRoot() {
        // worktree_path 是库里的数据。一旦有人往里写了别的路径，
        // 自动清理就成了删用户代码的工具，所以边界检查排在第一位。
        HubTask t = task(1L, "/home/wangchong/projects/mgiot-pms");
        when(remover.managed("/home/wangchong/projects/mgiot-pms")).thenReturn(false);
        assertFalse(recycler.recycleOne(t, remover));
        verify(remover, never()).remove(anyString(), anyString(), anyBoolean());
        // 关键断言：越界之后连"查有没有提交"都不该做。
        // 只断言"没删"是不够的 —— 后面任何一步失败也会导致没删，
        // 那样这条用例就抓不到"边界检查被删掉"这个缺陷（反向验证时实测过）。
        verify(delivery, never()).of(any());
    }

    @Test
    void refusesWhenNoCommitExists() {
        // 没有本地提交 = 工作区里那堆改动是唯一的成果。
        // 宁可留着占几百 MB，也不能把用户唯一的一份成果删掉。
        HubTask t = task(2L, "/home/wangchong/ai-hub/worktrees/wx-2-123");
        when(remover.managed(anyString())).thenReturn(true);
        TaskDelivery d = new TaskDelivery();
        d.setCommitSha(null);
        when(delivery.of(2L)).thenReturn(d);
        assertFalse(recycler.recycleOne(t, remover));
        verify(remover, never()).remove(anyString(), anyString(), anyBoolean());
        // 同上：没提交就不该去查项目、更不该走到删除那一步。
        verify(projectMapper, never()).selectById(any());
    }

    @Test
    void refusesWhenDeliveryRowMissing() {
        HubTask t = task(3L, "/home/wangchong/ai-hub/worktrees/wx-3");
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(3L)).thenReturn(null);
        assertFalse(recycler.recycleOne(t, remover));
        verify(remover, never()).remove(anyString(), anyString(), anyBoolean());
        verify(projectMapper, never()).selectById(any());
    }

    @Test
    void refusesWhenProjectMissing() {
        // 没有主仓库就没法走 git worktree remove —— 直接 rm -rf 会留悬空登记，
        // 之后 git worktree list 报错、同名分支也删不掉。
        HubTask t = task(4L, "/home/wangchong/ai-hub/worktrees/wx-4");
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(4L)).thenReturn(committed("abc1234"));
        when(projectMapper.selectById(any())).thenReturn(null);
        assertFalse(recycler.recycleOne(t, remover));
        verify(remover, never()).remove(anyString(), anyString(), anyBoolean());
    }

    @Test
    void removesUsingDirectoryNameNotTaskNo() {
        // 这条是回归用的：worktree 目录名是建它时用的 slug（wx-2-1796…），
        // 和正式任务号 TASK-10106 完全不是一回事。用任务号去删会删不到，
        // git 报 "not a working tree"，看起来像故障其实是路径没对上。
        HubTask t = task(5L, "/home/wangchong/ai-hub/worktrees/wx-2-1796359647939");
        t.setTaskNo("TASK-10106");
        t.setBranchName("task/wx-2-1796359647939");
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(5L)).thenReturn(committed("abcdef1234567890"));
        when(projectMapper.selectById(any())).thenReturn(project());

        assertTrue(recycler.recycleOne(t, remover));
        verify(remover).remove(eq("/home/wangchong/projects/mgiot-pms"),
                eq("wx-2-1796359647939"), eq(true));
    }

    @Test
    void marksCleanedAtAfterRemoval() {
        HubTask t = task(6L, "/home/wangchong/ai-hub/worktrees/tool-pms-1");
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(6L)).thenReturn(committed("0123456789abcdef"));
        when(projectMapper.selectById(any())).thenReturn(project());

        assertTrue(recycler.recycleOne(t, remover));
        verify(taskMapper).setWorktreeCleanedAt(eq(6L), any(LocalDateTime.class));
    }

    @Test
    void removalFailureIsSwallowed() {
        // 删不掉不是事故（可能有人正在里面看现场）。下一轮再试即可，
        // 但不能因此把任务标记成"已回收"，否则就再也不会重试了。
        HubTask t = task(7L, "/home/wangchong/ai-hub/worktrees/wx-7");
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(7L)).thenReturn(committed("abcd"));
        when(projectMapper.selectById(any())).thenReturn(project());
        org.mockito.Mockito.doThrow(new RuntimeException("contains modified or untracked files"))
                .when(remover).remove(anyString(), anyString(), anyBoolean());

        assertFalse(recycler.recycleOne(t, remover));
        verify(taskMapper, never()).setWorktreeCleanedAt(any(), any());
    }

    @Test
    void scheduledRunSkipsWhenNoRemover() {
        // 没装配实现方（例如单模块启动）时整体跳过，绝不回退成自己去 rm。
        WorktreeRecycler bare = new WorktreeRecycler(taskMapper, projectMapper,
                provider(null), provider(delivery), provider(null), taskService);
        assertEquals(0, bare.recycle());
    }

    @Test
    void scheduledRunToleratesQueryFailure() {
        when(taskMapper.selectRecyclableWorktrees(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new RuntimeException("db down"));
        assertEquals(0, recycler.recycle());
    }

    @Test
    void scheduledRunProcessesBatch() {
        HubTask a = task(8L, "/home/wangchong/ai-hub/worktrees/wx-8");
        HubTask b = task(9L, "/home/wangchong/ai-hub/worktrees/wx-9");
        when(taskMapper.selectRecyclableWorktrees(any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(a, b));
        when(remover.managed(anyString())).thenReturn(true);
        when(delivery.of(8L)).thenReturn(committed("aaa"));
        when(delivery.of(9L)).thenReturn(committed("bbb"));
        when(projectMapper.selectById(any())).thenReturn(project());

        assertEquals(2, recycler.recycle());
    }

    @Test
    void retentionIsReadFromSettings() {
        // 保留时长来自配置而不是硬编码：用户"马上要看现场"的容忍度会变。
        com.aihub.common.SettingReader r = mock(com.aihub.common.SettingReader.class);
        when(r.intValue(com.aihub.common.SettingKeys.WORKTREE_RETENTION_HOURS, 24)).thenReturn(0);
        WorktreeRecycler custom = new WorktreeRecycler(taskMapper, projectMapper,
                provider(remover), provider(delivery), provider(r), taskService);
        custom.recycle();
        // 0 小时 = 立刻可回收，查询下界应当是"现在"附近而不是 24 小时前
        verify(taskMapper).selectRecyclableWorktrees(
                org.mockito.ArgumentMatchers.argThat(
                        t -> t != null && t.isAfter(LocalDateTime.now().minusMinutes(5))),
                org.mockito.ArgumentMatchers.anyInt());
    }

    // ------------------------------------------------------------ helpers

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

    private static HubTask task(Long id, String worktreePath) {
        HubTask t = new HubTask();
        t.setId(id);
        t.setTaskNo("TASK-" + id);
        // projectId 必须给：没有项目就找不到主仓库，也就没法走 git worktree remove
        // （直接 rm 会留悬空登记）。这一条本身就是被保护的行为。
        t.setProjectId(1L);
        t.setWorktreePath(worktreePath);
        t.setFinishedAt(LocalDateTime.now().minusHours(30));
        return t;
    }

    private static TaskDelivery committed(String sha) {
        TaskDelivery d = new TaskDelivery();
        d.setCommitSha(sha);
        return d;
    }

    private static HubProject project() {
        HubProject p = new HubProject();
        p.setId(1L);
        p.setLocalPath("/home/wangchong/projects/mgiot-pms");
        return p;
    }
}
