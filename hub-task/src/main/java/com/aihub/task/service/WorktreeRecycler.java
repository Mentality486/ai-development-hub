package com.aihub.task.service;

import com.aihub.common.HubPaths;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import com.aihub.common.WorktreeRemover;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.mapper.HubTaskMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
 * <p><b>为什么以前必须先有本地提交才敢删，现在又改了</b>：删工作区就是删掉那些改动本身 ——
 * 若项目不允许本地提交、或提交失败，工作区里那堆未提交改动是<b>唯一</b>的成果，
 * 删掉就真没了。这条顾虑是对的，但原来的实现把它推广过头了：判据是"交付物表里有
 * commit_sha 才回收"，于是一个<b>干干净净、什么都没改</b>的工作区也永远删不掉。
 * 实测 8 个工作区全是 {@code git status --porcelain} 零行，其中 5 个没有提交，
 * 白占着几百 MB，而回收器每小时都在跳过它们。
 *
 * <p>现在的判据是"<b>删掉会不会丢东西</b>"，两条路都行：
 * <ol>
 *   <li>有本地提交 —— 改动在分支上，工作区里剩下的只是检出内容；</li>
 *   <li>没有提交，但工作区里也没有任何未提交改动 —— 那是个空壳，删掉不丢任何东西。</li>
 * </ol>
 * 第 2 条只有 git 能判断（{@code git status --porcelain}），所以问
 * {@link WorktreeRemover#clean}，回收器自己不跑 git。判不出来时它返回 false，
 * 也就是按"不干净"处理 —— 说干净说错一次的代价是不可逆的。
 *
 * <p><b>仍然绝不强删有改动的工作区</b>：那是用户（或 Agent）唯一的一份成果。
 * 这样的任务会一直留在候选集里、每小时被跳过一次，宁可占磁盘也不动它。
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
        // 托管根。挂进 SQL 是因为"不在这个根下面"的任务一定会被 recycleOne 拒掉，
        // 而留在候选集里就会占掉 LIMIT 名额 —— 详见 HubTaskMapper 里那段饥饿的说明。
        // 末尾补上分隔符，否则 /home/x/worktrees 会误配 /home/x/worktrees-old。
        String root = HubPaths.worktrees().toAbsolutePath().normalize() + "/";
        List<HubTask> candidates = new ArrayList<>();
        try {
            candidates.addAll(taskMapper.selectRecyclableWorktrees(before, root, BATCH));
        } catch (RuntimeException e) {
            log.warn("查出可回收工作区失败（下轮重试）：{}", e.getMessage());
            return 0;
        }
        // 第二条腿：没有本地提交、但工作区可能已经是空壳的任务。
        //
        // 为什么不合并成一条 SQL：那条查询的 commit 条件是防饥饿的护栏（见
        // selectRecyclableWorktrees 的注释），单独去掉它会让真有未提交改动的任务
        // 每轮占满名额、把正常的挤掉。两条查询各占各的名额，脏的只堵这一条腿。
        try {
            candidates.addAll(taskMapper.selectRecyclableWorktreesWithoutCommit(before, root, BATCH));
        } catch (RuntimeException e) {
            // 这条查不出来不影响前面那批 —— 它们已经在 candidates 里了
            log.warn("查出没有提交的可回收工作区失败（下轮重试）：{}", e.getMessage());
        }
        if (candidates.isEmpty()) {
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
            // 有没有把成果留下来？两条路都能证明"删掉不丢东西"：
            //   1. 有本地提交 —— 改动在分支上，工作区剩下的只是检出内容；
            //   2. 没有提交，但工作区里也没有任何未提交改动 —— 那是个空壳。
            // 第 2 条是这次补的。原来的判据只有第 1 条，本意是怕删掉用户唯一那份成果，
            // 但把"干净的空壳"也一并判死了：项目关掉自动提交时 commit_sha 恒为 NULL，
            // 于是工作区哪怕一个改动都没有也永远删不掉。实测 8 个工作区全干净、
            // 5 个没有提交，白占着磁盘，而回收器每小时都在跳过它们。
            TaskDeliveryService delivery = deliveryProvider == null
                    ? null : deliveryProvider.getIfAvailable();
            String commitSha = delivery == null ? null : committedSha(delivery, task.getId());
            if (commitSha == null) {
                // 没有提交不等于有成果。真正该怕的是"有没提交的改动"，这只有 git 知道，
                // 所以判据问 wt.state(路径) 而不是自己猜。判不出来时它回 dirty（按脏处理）——
                // 说"干净"说错一次的代价是不可逆的。
                //
                // 用 state() 而不是 clean()：这句话会进 WARN 日志，而"还有未提交的改动"
                // 只对其中一种情况成立。实测把"不是 git 仓库的目录"也描成了有改动，
                // 人去翻会一无所获 —— 诊断错比没有诊断更费时间。
                WorktreeRemover.WorktreeState state = wt.state(path);
                if (!state.clean()) {
                    log.warn("任务 {} 的工作区不回收：{}（路径 {}）",
                            task.getTaskNo(), state.why(), path);
                    return false;
                }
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
            // force=true 只在真的有提交时用。
            //
            // 有提交时：改动已经在分支上，工作区里剩下的只是检出内容，不走 force 的话
            // git 会因为"有未跟踪文件"拒绝删除（例如 target/）。
            // 没有提交时：能走到这里说明已经确认过工作区是干净的，此时仍有未跟踪文件
            // 就只可能是构建产物，但**不该由我们替用户决定**它们能不能删 ——
            // 那是 Agent 或用户自己放进去的东西，force=false 让 git 自己判断，
            // 报错就留着，下轮再看。宁可多留一轮，也不要一次删错。
            wt.remove(project.getLocalPath(), taskNoOf(task, path), commitSha != null);
            taskMapper.setWorktreeCleanedAt(task.getId(), LocalDateTime.now());
            taskService.log(task.getId(), TaskLog.TYPE_STATE, recordText(path, task, commitSha));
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

    /**
     * 回收之后写进任务日志的那句话。
     *
     * <p>有提交和没提交要说清楚，因为"改动在哪"的答案完全不同：有提交时说分支与提交号，
     * 人可以直接 {@code git show} 去看；没提交时不能含糊地说"改动保留在分支上" ——
     * 那会让人以为有东西可找，其实什么也没改。这是 TASK-10115 那类事故的另一种形态：
     * 报告说得很像成果还在，实际什么都没有。
     */
    private static String recordText(String path, HubTask task, String commitSha) {
        if (commitSha == null) {
            return "工作区已回收（" + path + "）。这个任务没有产生本地提交，"
                    + "回收前已确认工作区里没有未提交的改动，所以没有内容丢失";
        }
        return "工作区已回收（" + path + "）。改动保留在分支 " + nz(task.getBranchName())
                + " 的提交 " + commitSha.substring(0, Math.min(8, commitSha.length())) + " 上";
    }
}
