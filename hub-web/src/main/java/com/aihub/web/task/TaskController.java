package com.aihub.web.task;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.HubPaths;
import com.aihub.common.R;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.entity.TaskType;
import com.aihub.task.service.TaskDispatcher;
import com.aihub.task.service.TaskService;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 任务管理接口。路径与需求文档第六节的 /api/tasks 一致。 */
@RestController
@RequestMapping("/api/tasks")
public class TaskController {

    private final TaskService taskService;
    private final TaskDispatcher dispatcher;
    private final AuditService audit;
    private final com.aihub.system.user.UserService userService;

    /**
     * 交付物读取服务。
     *
     * <p>用可空的注入而不是构造器强制：{@code TaskController} 在单测里是
     * {@code new} 出来的（{@code ChannelWhitelistGuardTest} 等），
     * 多一个必填参数就得改一批测试；而交付物是纯附加功能，缺了它
     * 其它端点照常工作，只是 {@code /delivery} 返回"读不到"。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aihub.task.service.TaskDeliveryService deliveryService;

    /** 建 worktree 用；缺失时退回通用工作目录（不影响其它端点）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aihub.runtime.worktree.WorktreeService worktreeService;

    /** 查项目路径用；缺失时同样退回通用工作目录。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aihub.project.service.ProjectService projectService;

    public TaskController(TaskService taskService, TaskDispatcher dispatcher, AuditService audit,
                          com.aihub.system.user.UserService userService) {
        this.taskService = taskService;
        this.dispatcher = dispatcher;
        this.audit = audit;
        this.userService = userService;
    }

    /** 建任务入参。title / 复杂度 / 类型都可省，省了由服务端推断。 */
    public record CreateTaskBody(
            String title,
            @NotBlank(message = "requirement 不能为空") String requirement,
            String taskType,
            String complexity,
            String preferredAgentKey,
            String cwd,
            Long projectId,
            String requestId) {
    }

    @PostMapping
    public R<Map<String, Object>> create(@RequestBody CreateTaskBody body) {
        Long userId = currentUserId();
        Prepared ws = prepareCwd(userId, body.projectId(), body.cwd());
        HubTask t;
        try {
            t = taskService.create(new TaskService.CreateRequest(
                    body.title(), body.requirement(), body.taskType(), body.complexity(),
                    body.preferredAgentKey(), ws.cwd(),
                    body.projectId(), userId, body.requestId()));
        } catch (RuntimeException e) {
            // 建任务失败就把刚建出来的工作区还回去。
            //
            // 不还的后果不是"多一个目录"：这个目录在库里没有任何一行指向它，
            // 回收器永远看不见它（候选集是从 hub_task 里取的），只能靠人手工删。
            // 实测踩到两次：一次是我传错字段名触发"需求不能为空"，
            // 一次是压测时队列已满 —— 每次都静静留下 20 多 MB。
            //
            // 只在"任务没建成"时清：建成之后这个工作区就归那个任务所有，
            // 由回收器按正常的保留期处理，这里动它等于把正在跑的任务抽掉地板。
            discardWorktree(ws);
            throw e;
        }
        // 创建完立即尝试推进：小任务不必等 5 秒轮询，用户体验差别很大
        dispatcher.dispatchNow(t);
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_TASK, t.getTaskNo(),
                "新建任务 " + t.getTaskNo() + "：" + t.getTitle(),
                "需求原文：" + body.requirement());
        return R.ok(view(t));
    }

    /**
     * 这次请求占用的工作区：可能是一个刚建好的 worktree，也可能是调用方给的路径。
     *
     * <p>{@code projectPath} 与 {@code slug} 都非空才表示"可以撤销"。
     */
    private record Prepared(String cwd, String projectPath, String slug) {
        static Prepared plain(String cwd) {
            return new Prepared(cwd, null, null);
        }

        boolean undoable() {
            return projectPath != null && slug != null;
        }
    }

    /**
     * 撤销建任务时顺带建出来的工作区。
     *
     * <p>失败只记日志不抛：这条路径本来就在处理一个更重要的异常，
     * 用一个清理失败的异常把它盖掉，会让调用方看到完全不相干的原因。
     */
    private void discardWorktree(Prepared ws) {
        if (!ws.undoable() || worktreeService == null) {
            return;
        }
        try {
            worktreeService.remove(ws.projectPath(), ws.slug(), true);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(TaskController.class)
                    .warn("建任务失败后回收工作区 {} 也失败了：{}", ws.cwd(), e.getMessage());
        }
    }

    @GetMapping
    public R<Map<String, Object>> list(@RequestParam(required = false) String status,
                                       @RequestParam(defaultValue = "50") int limit) {
        Long me = currentUserId();
        // 团队长看全部，普通成员只看自己发起的（含绑定前无归属的历史任务）。
        // 判断放在这里而不是 service 里，是因为"谁是团队长"属于账号体系，不该让 hub-task 依赖 hub-system。
        boolean viewAll = me == null || userService.isTeamLead(me);

        List<Map<String, Object>> items = new ArrayList<>();
        for (HubTask t : taskService.list(status, Math.min(limit, 200), me, viewAll)) {
            items.add(view(t));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        // 汇总永远是全团队的：这是"系统现在忙不忙"，不是"我忙不忙"。
        // 按可见范围裁剪会让成员看到"今天 0 个任务"而实际系统在跑。
        m.put("summary", taskService.summary());
        m.put("dispatcher", dispatcher.runtime());
        m.put("viewAll", viewAll);
        return R.ok(m);
    }

    @GetMapping("/summary")
    public R<Map<String, Object>> summary() {
        return R.ok(taskService.summary());
    }

    /** 任务详情：含步骤、Agent 分配与日志（需求第十节"任务执行详情"要展示的全部内容）。 */
    @GetMapping("/{taskNo}")
    public R<Map<String, Object>> detail(@PathVariable String taskNo) {
        HubTask t = requireVisible(taskNo);
        Map<String, Object> m = view(t);
        List<Map<String, Object>> steps = new ArrayList<>();
        for (TaskStep s : taskService.steps(t.getId())) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("id", s.getId());
            sm.put("seq", s.getSeq());
            sm.put("title", s.getTitle());
            sm.put("description", s.getDescription());
            sm.put("status", s.getStatus());
            sm.put("dependsOn", s.getDependsOn());
            sm.put("outputSummary", s.getOutputSummary());
            sm.put("errorMessage", s.getErrorMessage());
            sm.put("runId", s.getRunId());
            steps.add(sm);
        }
        List<Map<String, Object>> agents = new ArrayList<>();
        for (TaskAgent ta : taskService.agents(t.getId())) {
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("agentId", ta.getAgentId());
            am.put("role", ta.getRole());
            am.put("score", ta.getScore());
            am.put("scoreDetail", ta.getScoreDetail());
            am.put("status", ta.getStatus());
            agents.add(am);
        }
        List<Map<String, Object>> logs = new ArrayList<>();
        for (TaskLog l : taskService.logs(t.getId(), 500)) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("id", l.getId());
            lm.put("type", l.getLogType());
            lm.put("level", l.getLevel());
            lm.put("content", l.getContent());
            lm.put("time", l.getCreatedAt());
            logs.add(lm);
        }
        m.put("steps", steps);
        m.put("agents", agents);
        m.put("logs", logs);
        return R.ok(m);
    }

    @GetMapping("/{taskNo}/logs")
    public R<List<Map<String, Object>>> logs(@PathVariable String taskNo,
                                             @RequestParam(defaultValue = "500") int limit) {
        HubTask t = requireVisible(taskNo);
        List<Map<String, Object>> logs = new ArrayList<>();
        for (TaskLog l : taskService.logs(t.getId(), Math.min(limit, 2000))) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("type", l.getLogType());
            lm.put("level", l.getLevel());
            lm.put("content", l.getContent());
            lm.put("time", l.getCreatedAt());
            logs.add(lm);
        }
        return R.ok(logs);
    }

    /**
     * 任务的交付物：改动文件清单、diff 全文、本地提交。
     *
     * <p><b>修的是什么</b>（体检报告 S8）：原来任务成功之后，库里只有一句
     * {@code diff_stat = "改动文件 3 个"}，diff 全文从不落库、也没有任何接口能取。
     * 于是用户看到的"成功"是一个结论，不是一个能验收的成果 ——
     * 他甚至没法确认 Agent 到底改了哪三行。
     *
     * <p>这里单独一个端点而不是塞进 {@code detail}：diff 全文可能有几万行
     * （落库上限 {@code TaskDelivery.DIFF_MAX_CHARS = 200_000}），
     * 每次打开任务详情都拖一遍会把页面拖垮。
     */
    @GetMapping("/{taskNo}/delivery")
    public R<Map<String, Object>> delivery(@PathVariable String taskNo) {
        HubTask t = requireVisible(taskNo);
        if (deliveryService == null) {
            return R.ok(Map.of("available", false,
                    "note", "交付物服务未装配，无法读取改动内容"));
        }
        com.aihub.task.entity.TaskDelivery d = deliveryService.of(t.getId());
        if (d == null) {
            // 说清楚"为什么没有"，而不是返回一个空对象让前端猜。
            String note = t.getFinishedAt() == null
                    ? "任务还没结束，改动还没归档"
                    : "这次任务没有归档交付物（可能是升级前跑的，或者工作区里本来就没有改动）";
            return R.ok(Map.of("available", false, "note", note));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", true);
        m.put("changedFiles", d.getChangedFiles());
        m.put("addedLines", d.getAddedLines());
        m.put("deletedLines", d.getDeletedLines());
        m.put("diffTruncated", Boolean.TRUE.equals(d.getDiffTruncated()));
        m.put("commitSha", d.getCommitSha());
        m.put("commitMessage", d.getCommitMessage());
        m.put("committedAt", d.getCommittedAt());
        m.put("diff", deliveryService.diffOf(t.getId()));
        return R.ok(m);
    }

    @PostMapping("/{taskNo}/cancel")
    public R<Map<String, Object>> cancel(@PathVariable String taskNo) {
        requireVisible(taskNo);
        HubTask t = taskService.cancel(taskNo);
        // 取消是会打断正在跑的 Agent 的动作，必须留痕：事后要能回答"谁在什么时候叫停的"
        audit.ok(AuditLog.ACTION_CANCEL, AuditLog.TARGET_TASK, taskNo,
                "取消任务 " + taskNo);
        return R.ok(view(t));
    }

    @PostMapping("/{taskNo}/pause")
    public R<Map<String, Object>> pause(@PathVariable String taskNo) {
        requireVisible(taskNo);
        HubTask t = taskService.pause(taskNo);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_TASK, taskNo,
                "暂停任务 " + taskNo);
        return R.ok(view(t));
    }

    @PostMapping("/{taskNo}/resume")
    public R<Map<String, Object>> resume(@PathVariable String taskNo) {
        requireVisible(taskNo);
        HubTask t = taskService.resume(taskNo);
        dispatcher.dispatchNow(t);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_TASK, taskNo,
                "恢复任务 " + taskNo);
        return R.ok(view(t));
    }

    @PostMapping("/{taskNo}/retry")
    public R<Map<String, Object>> retry(@PathVariable String taskNo) {
        // 先按业务规则做状态重置，再显式触发一次推进。
        // 不能只依赖轮询：单步任务重试后用户期望立刻看到动静。
        HubTask prepare = requireVisible(taskNo);
        if (TaskStatus.FAILED.equals(prepare.getStatus()) || TaskStatus.CANCELLED.equals(prepare.getStatus())) {
            prepare = taskService.retry(taskNo);
        }
        dispatcher.dispatchNow(prepare);
        audit.ok(AuditLog.ACTION_RETRY, AuditLog.TARGET_TASK, taskNo,
                "重试任务 " + taskNo);
        return R.ok(view(taskService.getByNo(taskNo)));
    }

    /**
     * 手工把任务的改动合并回项目默认分支。
     *
     * <p>按 S9 的语义，任务成功时会自动尝试合并一次（默认开启），但用户可能把
     * {@code allowMergeMain} 关掉，而且"目标分支上有别人的新提交、快进不了"
     * 是需要人处理一下再重试的正常情况。
     *
     * <p><b>人点的不受那个开关约束</b>：开关管的是"别自动替我合并"，
     * 而这里是人自己按下去的，含义完全不同。其余判据照旧（必须是本系统
     * 创建的 worktree、项目要填默认分支、任务得是成功的）。
     */
    @PostMapping("/{taskNo}/merge")
    public R<Map<String, Object>> merge(@PathVariable String taskNo) {
        HubTask t = requireVisible(taskNo);
        Map<String, Object> result = dispatcher.mergeNow(t);
        String status = String.valueOf(result.get("status"));
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_TASK, taskNo,
                "手工合并任务 " + taskNo + " → " + status);
        if ("FAILED".equals(status)) {
            // 失败原因必须回到界面上：只说"合并失败"等于让人去翻日志。
            return R.fail(com.aihub.common.ErrorCode.INTERNAL_ERROR,
                    String.valueOf(result.get("note")));
        }
        return R.ok(result);
    }

    /** 视图：给前端的字段集合，附带中文标签，避免前端各自维护状态字典。 */
    private Map<String, Object> view(HubTask t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("taskNo", t.getTaskNo());
        m.put("title", t.getTitle());
        m.put("rawRequirement", t.getRawRequirement());
        m.put("taskType", t.getTaskType());
        m.put("taskTypeLabel", TaskType.label(t.getTaskType()));
        m.put("complexity", t.getComplexity());
        m.put("complexityLabel", TaskType.complexityLabel(t.getComplexity()));
        m.put("status", t.getStatus());
        m.put("statusLabel", TaskStatus.label(t.getStatus()));
        m.put("priority", t.getPriority());
        m.put("analysisSummary", t.getAnalysisSummary());
        m.put("dispatchReason", t.getDispatchReason());
        m.put("primaryAgentId", t.getPrimaryAgentId());
        m.put("collaboratorAgentIds", t.getCollaboratorAgentIds());
        m.put("worktreePath", t.getWorktreePath());
        m.put("branchName", t.getBranchName());
        m.put("resultSummary", t.getResultSummary());
        m.put("errorMessage", t.getErrorMessage());
        m.put("buildResult", t.getBuildResult());
        m.put("testResult", t.getTestResult());
        m.put("diffStat", t.getDiffStat());
        // 本地提交号：没有它，任务"成功"之后就只剩一堆散落在工作区里的改动，
        // 用户拿到的是"改了 3 个文件"这句统计，而不是能落地的成果。
        m.put("commitSha", t.getCommitSha());
        // 合并回默认分支的结果。这三个字段是"成果到底进没进主分支"的唯一答案，
        // 没有它们，用户只能从"任务成功"去猜，而修复前猜错的概率是 100%。
        m.put("mergeStatus", t.getMergeStatus());
        m.put("mergeSha", t.getMergeSha());
        m.put("mergeNote", t.getMergeNote());
        m.put("mergedAt", t.getMergedAt());
        m.put("worktreeCleanedAt", t.getWorktreeCleanedAt());
        // 挂在哪张审批单上。没有它，"待审批"这个状态页面上只是一句标签 ——
        // 人看不见是哪一步、要批什么，只能去审批中心里一条条翻。
        m.put("pendingApprovalNo", t.getPendingApprovalNo());
        m.put("startedAt", t.getStartedAt());
        m.put("finishedAt", t.getFinishedAt());
        m.put("retryCount", t.getRetryCount());
        m.put("maxRetry", t.getMaxRetry());
        m.put("createdAt", t.getCreatedAt());
        return m;
    }

    /**
     * 给任务准备一个工作目录。
     *
     * <p>优先用调用方给的 cwd；给了 projectId 却没给 cwd 时，<b>必须为它建一个
     * git worktree</b>，不能退回通用目录。
     *
     * <p>这是实测出来的缺口：网页上选好「明景 PMS」建任务，任务却跑到
     * {@code ~/ai-hub/worktrees/tasks}（一个不是 git 仓库的空目录）里去执行 ——
     * Agent 读不到项目代码，编译验收必然失败，而失败信息只会说
     * "编译验收未通过"，看不出根因。微信那条链路一直有 worktree（走
     * {@code ChannelTaskRouter}），只有网页这条漏了，所以这个问题在
     * 微信侧永远看不见。
     *
     * <p>返回值不只是路径：建出来的工作区<b>先于任务存在</b>，所以万一后面
     * 落库失败，还得知道去哪个仓库、删哪个 slug。只回一个 String 的话，
     * 那个目录就成了没主的东西 —— 库里的回收器是从 hub_task 取候选的，
     * 没有行指向它，它永远不在候选集里。
     */
    private Prepared prepareCwd(Long userId, Long projectId, String cwd) {
        if (cwd != null && !cwd.isBlank()) {
            return Prepared.plain(cwd);
        }
        if (projectId != null && worktreeService != null) {
            com.aihub.project.entity.HubProject project = projectService.getById(projectId);
            if (project != null && project.getLocalPath() != null
                    && !project.getLocalPath().isBlank()) {
                String slug = "web-" + userId + "-" + System.currentTimeMillis();
                try {
                    com.aihub.runtime.worktree.WorktreeService.WorktreeResult wt =
                            worktreeService.create(project.getLocalPath(), slug,
                                    project.getDefaultBranch(), true);
                    // 把 slug 与主仓库路径一起带回去：建任务这一步万一失败，
                    // 得有人知道该删哪个目录、去哪个仓库删。
                    return new Prepared(wt.path(), project.getLocalPath(), slug);
                } catch (RuntimeException e) {
                    // 建 worktree 失败时不要静默退回通用目录 —— 那等于让 Agent
                    // 在一个空目录里假装干活，最后以"编译失败"收场，比直接报错更难查。
                    throw new BusinessException(
                            com.aihub.common.ErrorCode.PROJECT_PATH_INVALID,
                            "为任务创建独立工作区失败：" + e.getMessage()
                                    + "（项目：" + project.getName() + " → " + project.getLocalPath() + "）");
                }
            }
        }
        return Prepared.plain(defaultCwd(null));
    }

    private String defaultCwd(String cwd) {
        if (cwd != null && !cwd.isBlank()) {
            return cwd;
        }
        // 没有项目时会落到一个通用工作区，而不是当前进程目录——
        // 让 Agent 在 Hub 自己的源码目录里跑是危险的。
        String path = HubPaths.tasksWorktreePath();
        // 目录不存在就建出来。
        //
        // 踩到的场景：全新环境第一次建任务，直接报「工作目录不存在:
        // /home/wangchong/ai-hub/worktrees/tasks」—— 用户什么都没做错，
        // 只是从来没建过这个目录，而它本来就是系统自己该准备的。
        // 压测时 50 个任务全被这条拒绝，才注意到默认工作区根本没人创建。
        try {
            java.nio.file.Files.createDirectories(java.nio.file.Path.of(path));
        } catch (java.io.IOException e) {
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.PROJECT_PATH_INVALID,
                    "无法创建任务工作目录 " + path + "：" + e.getMessage()
                            + "。请确认该路径可写，或到「项目管理」指定一个已存在的目录");
        }
        return path;
    }

    /**
     * 任务可见范围：与列表口径一致 —— 团队长 / 无登录态看全部，
     * 普通成员只能看自己发起的任务（以及绑定账号前无归属的历史任务）。
     *
     * <p>列表已经按这个口径裁剪，但详情、日志以及按编号操作的任务端点
     * 如果不再校验一次，知道 taskNo 的人就能绕过列表直接看到/操作别人的任务。
     */
    private HubTask requireVisible(String taskNo) {
        HubTask t = taskService.getByNo(taskNo);
        Long me = currentUserId();
        if (me == null || userService.isTeamLead(me)) {
            return t;
        }
        if (t.getUserId() != null && !t.getUserId().equals(me)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该任务");
        }
        return t;
    }

    private Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof LoginUser u) {
            return u.id();
        }
        return null;
    }
}
