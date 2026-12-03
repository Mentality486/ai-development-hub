package com.aihub.web.runtime;

import com.aihub.common.R;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Worktree 与执行环境的运维接口。
 *
 * <p>这些接口主要给"项目管理"页的探查与排障用：看某项目当前挂了哪些 worktree、
 * 手动清掉卡住的、以及查看执行引擎对 JDK/Maven 的探测结果。
 *
 * <p>注意所有写操作都要求显式传项目路径，不接受"清理所有 worktree"这种危险动作 ——
 * 那会把正在跑的任务工作区一起删掉。
 */
@RestController
@RequestMapping("/api/runtime")
public class RuntimeController {

    private final WorktreeService worktreeService;
    private final EnvironmentProbe environmentProbe;
    private final AuditService audit;
    private final com.aihub.project.service.ProjectService projectService;

    public RuntimeController(WorktreeService worktreeService, EnvironmentProbe environmentProbe,
                             AuditService audit,
                             com.aihub.project.service.ProjectService projectService) {
        this.worktreeService = worktreeService;
        this.environmentProbe = environmentProbe;
        this.audit = audit;
        this.projectService = projectService;
    }

    /**
     * 校验这个目录能不能动。
     *
     * <p>这组接口收的是路径字符串而不是项目 id，所以不能靠 {@code requireAccessible(id)}。
     * 但也不能因为"路径不好校验"就不校验 —— 实测普通成员往
     * {@code POST /api/runtime/worktrees} 传别人的项目路径，能建出工作区并开分支。
     */
    private com.aihub.project.entity.HubProject requirePath(String projectPath) {
        Long me = com.aihub.web.security.WhoAmI.userId();
        String who = me == null ? "当前调用方"
                : (com.aihub.web.security.WhoAmI.username() == null ? ("用户 #" + me)
                        : com.aihub.web.security.WhoAmI.username());
        return projectService.requireAccessibleByPath(me, projectPath, who);
    }

    /** 某项目当前的所有 worktree（含主工作副本）。 */
    @GetMapping("/worktrees")
    public R<List<WorktreeService.WorktreeInfo>> listWorktrees(@RequestParam String projectPath) {
        requirePath(projectPath);
        return R.ok(worktreeService.list(projectPath));
    }

    /** 为一个任务号创建独立工作区。 */
    @PostMapping("/worktrees")
    public R<WorktreeService.WorktreeResult> createWorktree(@RequestBody CreateWorktreeRequest req) {
        com.aihub.project.entity.HubProject p = requirePath(req.projectPath());
        WorktreeService.WorktreeResult r = worktreeService.create(p.getLocalPath(), req.taskNo(),
                req.baseBranch(), req.createBranch() == null || req.createBranch());
        // 建工作区会真的在磁盘上复制一份代码并开分支，属于"改了本机状态"
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_RUNTIME, req.taskNo(),
                "为 " + p.getLocalPath() + " 创建工作区 " + r.path());
        return R.ok(r);
    }

    /** 清理任务工作区。force=false 时若有未提交改动会被拒绝。 */
    @DeleteMapping("/worktrees")
    public R<Void> removeWorktree(@RequestParam String projectPath,
                                  @RequestParam String taskNo,
                                  @RequestParam(defaultValue = "false") boolean force) {
        com.aihub.project.entity.HubProject p = requirePath(projectPath);
        worktreeService.remove(p.getLocalPath(), taskNo, force);
        // 删工作区会连带丢掉里面的未提交改动，必须能查到是谁删的、是不是强删的
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_RUNTIME, taskNo,
                "清理工作区 " + taskNo + (force ? "（强制，丢弃了未提交改动）" : ""));
        return R.ok(null, "已清理");
    }

    /**
     * 执行环境探测：JDK、Maven、Node、Git 的实际版本与路径。
     *
     * <p>为什么要这个接口：需求要求每个开发任务按项目的 {@code jdkVersion} 注入 JAVA_HOME，
     * 而本机存在双 JDK（Hub 用 21、明景 PMS 用 17）。页面上必须能看到
     * "某项目的 JDK 17 到底解析到哪个路径、那个路径在不在"，否则任务失败时只能靠猜。
     */
    @GetMapping("/environment")
    public R<Map<String, Object>> environment() {
        return R.ok(environmentProbe.probe());
    }

    /** 创建请求。 */
    public record CreateWorktreeRequest(String projectPath, String taskNo, String baseBranch, Boolean createBranch) {
    }
}
