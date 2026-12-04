package com.aihub.task.service;

import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import com.aihub.common.WorktreeRemover;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.mapper.HubTaskMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 回收任务工作区。
 *
 * <p><b>修的是什么</b>（体检报告 S8）：{@code WorktreeService.remove} 只被
 * {@code RuntimeController} 的一个手工端点调用，全仓没有任何自动清理。
 * 于是每跑一个任务就在 {@code ~/ai-hub/worktrees/} 下留一份工作副本，
 * 而且没人知道它还在。实测到的后果是双份的：
 * <ul>
 *   <li>磁盘上堆着一堆没人认领的目录；</li>
 *   <li>库里 {@code hub_task.worktree_path} 指向的目录被人手工删掉之后，
 *       任务详情页仍然显示那个路径 —— 三个任务就是这么变成死链的。</li>
 * </ul>
 *
 * <p><b>为什么只回收终态且留够时间的任务</b>：刚失败的任务用户往往要去看现场，
 * 立刻删掉等于把现场毁了。默认留 24 小时（可配），到期才动。
 *
 * <p><b>为什么必须先有本地提交才敢删</b>：删工作区就是删掉那些改动本身。
 * 若项目不允许本地提交、或提交失败，那么工作区里那堆未提交改动是<b>唯一</b>的成果，
 * 删掉就真没了。所以：交付物表里有 commit_sha 才回收，否则一律跳过并记日志 ——
 * 宁可留着占几百 MB，也不能把用户唯一的一份成果删掉。
 */
@Component
public class WorktreeRecycler {

    private static final Logger log = LoggerFactory.getLogger(WorktreeRecycler.class);

    /** 每轮最多回收几个，避免一次删太多把 IO 打满。下一轮继续。 */
    private static final int BATCH = 5;

    /** 默认保留时长（小时）。 */
    private static final int DEFAULT_RETENTION_HOURS = 24;

    private final HubTaskMapper taskMapper;
    private final HubProjectMapper projectMapper;
    private final ObjectProvider<WorktreeRemover> worktreeProvider;
    private final ObjectProvider<TaskDeliveryService> deliveryProvider;
    private final ObjectProvider<SettingReader> settingReaderProvider;
    private final TaskService taskService;

    public WorktreeRecycler(HubTaskMapper taskMapper,
                            HubProjectMapper projectMapper,
                            ObjectProvider<WorktreeRemover> worktreeProvider,
                            ObjectProvider<TaskDeliveryService> deliveryProvider,
                            ObjectProvider<SettingReader> settingReaderProvider,
                            TaskService taskService) {
        this.taskMapper = taskMapper;
        this.projectMapper = projectMapper;
        this.worktreeProvider = worktreeProvider;
        this.deliveryProvider = deliveryProvider;
        this.settingReaderProvider = settingReaderProvider;
        this.taskService = taskService;
    }

    /**
     * 定期回收。
     *
     * <p>一小时一轮：这件事不急，而它要跑真实的 {@code git worktree remove}，
     * 太频繁只会制造无谓的磁盘抖动。
     */
    @Scheduled(fixedDelayString = "${hub.task.worktree-recycle-interval-ms:3600000}",
            initialDelay = 180_000)
    public int recycle() {
        WorktreeRemover wt = worktreeProvider == null ? null : worktreeProvider.getIfAvailable();
        if (wt == null) {
            return 0;
        }
        int hours = retentionHours();
        LocalDateTime before = LocalDateTime.now().minusHours(hours);
        List<HubTask> candidates;
        try {
            candidates = taskMapper.selectRecyclableWorktrees(before, BATCH);
        } catch (RuntimeException e) {
            log.warn("查出可回收工作区失败（下轮重试）：{}", e.getMessage());
            return 0;
        }
        int done = 0;
        for (HubTask t : candidates) {
            if (recycleOne(t, wt)) {
                done++;
            }
        }
        if (done > 0) {
            log.info("本轮回收了 {} 个任务工作区（保留时长 {} 小时）", done, hours);
        }
        return done;
    }

    /**
     * 回收一个任务的工作区。
     *
     * @return true 表示真的删掉了
     */
    public boolean recycleOne(HubTask task, WorktreeRemover wt) {
        try {
            String path = task.getWorktreePath();
            if (path == null || path.isBlank() || !wt.managed(path)) {
                // 不是本系统托管目录里的东西，一律不碰。
                // 这一条比"删得掉"重要得多：worktree_path 是库里的数据，
                // 一旦有人写进了别的路径，自动清理就成了删用户代码的工具。
                return false;
            }
            // 有没有把成果留下来？
            TaskDeliveryService delivery = deliveryProvider == null
                    ? null : deliveryProvider.getIfAvailable();
            String commitSha = delivery == null ? null : committedSha(delivery, task.getId());
            if (commitSha == null) {
                // 正常情况下走不到这里：SQL 已经把"没有本地提交"的任务排除在候选集之外
                // （详见 selectRecyclableWorktrees 的注释 —— 留在取数之后会饿死后面的任务）。
                // 这条是兜底：交付物被人手工删掉之类的意外。
                // 只打 log 不写任务日志：这个分支每轮都会命中同一批任务，
                // 写进 hub_task_log 就是每小时重复一条同样的话，把真正有用的记录埋掉。
                log.warn("任务 {} 的工作区暂不回收：查不到本地提交（路径 {}）", task.getTaskNo(), path);
                return false;
            }
            HubProject project = task.getProjectId() == null
                    ? null : projectMapper.selectById(task.getProjectId());
            if (project == null || project.getLocalPath() == null) {
                // 没有主仓库就没法走 git worktree remove（它会留下悬空登记）。
                // 这条同样只打 log：项目被删掉的任务会永远命中这里，
                // 写进任务日志就成了每小时一条的噪音。
                log.warn("任务 {} 的工作区暂不回收：找不到项目主仓库，无法用 git worktree remove 正规清理",
                        task.getTaskNo());
                return false;
            }
            // force=true：改动已提交在任务分支上，工作区里剩下的只是检出内容，
            // 不走 force 的话 git 会因为"有未跟踪文件"拒绝删除（例如 target/）。
            wt.remove(project.getLocalPath(), taskNoOf(task, path), true);
            taskMapper.setWorktreeCleanedAt(task.getId(), LocalDateTime.now());
            taskService.log(task.getId(), TaskLog.TYPE_STATE,
                    "工作区已回收（" + path + "）。改动保留在分支 " + nz(task.getBranchName())
                            + " 的提交 " + commitSha.substring(0, Math.min(8, commitSha.length())) + " 上");
            return true;
        } catch (RuntimeException e) {
            log.warn("回收任务 {} 的工作区失败：{}", task.getTaskNo(), e.getMessage());
            return false;
        }
    }

    private String committedSha(TaskDeliveryService delivery, Long taskId) {
        com.aihub.task.entity.TaskDelivery d = delivery.of(taskId);
        if (d == null) {
            return null;
        }
        String sha = d.getCommitSha();
        return sha == null || sha.isBlank() ? null : sha;
    }

    /**
     * 从工作区路径取回目录名，作为 {@code WorktreeService.remove} 的任务号。
     *
     * <p>不能直接用 {@code task.getTaskNo()}：worktree 目录名是建它时用的那个 slug
     * （微信任务是 {@code wx-2-1796...}，工具任务是 {@code tool-pms-1796...}），
     * 和正式任务号 {@code TASK-10106} 完全不是一回事。用任务号去删会删不到、
     * 然后 git 报"not a working tree"，看起来像故障其实是路径没对上。
     */
    private static String taskNoOf(HubTask task, String path) {
        try {
            String name = java.nio.file.Path.of(path).getFileName().toString();
            return name.isBlank() ? task.getTaskNo() : name;
        } catch (RuntimeException e) {
            return task.getTaskNo();
        }
    }

    private int retentionHours() {
        SettingReader r = settingReaderProvider == null ? null : settingReaderProvider.getIfAvailable();
        if (r == null) {
            return DEFAULT_RETENTION_HOURS;
        }
        int v = r.intValue(SettingKeys.WORKTREE_RETENTION_HOURS, DEFAULT_RETENTION_HOURS);
        return v < 0 ? DEFAULT_RETENTION_HOURS : v;
    }

    private static String nz(String s) {
        return s == null ? "-" : s;
    }
}
