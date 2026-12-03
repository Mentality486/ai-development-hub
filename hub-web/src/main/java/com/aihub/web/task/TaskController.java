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
        HubTask t = taskService.create(new TaskService.CreateRequest(
                body.title(), body.requirement(), body.taskType(), body.complexity(),
                body.preferredAgentKey(), defaultCwd(body.cwd()), body.projectId(), userId,
                body.requestId()));
        // 创建完立即尝试推进：小任务不必等 5 秒轮询，用户体验差别很大
        dispatcher.dispatchNow(t);
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_TASK, t.getTaskNo(),
                "新建任务 " + t.getTaskNo() + "：" + t.getTitle(),
                "需求原文：" + body.requirement());
        return R.ok(view(t));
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
        m.put("startedAt", t.getStartedAt());
        m.put("finishedAt", t.getFinishedAt());
        m.put("retryCount", t.getRetryCount());
        m.put("maxRetry", t.getMaxRetry());
        m.put("createdAt", t.getCreatedAt());
        return m;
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
