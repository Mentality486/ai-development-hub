package com.aihub.web.runtime;

import com.aihub.common.R;
import com.aihub.runtime.worktree.WorktreeService;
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

    public RuntimeController(WorktreeService worktreeService, EnvironmentProbe environmentProbe) {
        this.worktreeService = worktreeService;
        this.environmentProbe = environmentProbe;
    }

    /** 某项目当前的所有 worktree（含主工作副本）。 */
    @GetMapping("/worktrees")
    public R<List<WorktreeService.WorktreeInfo>> listWorktrees(@RequestParam String projectPath) {
        return R.ok(worktreeService.list(projectPath));
    }

    /** 为一个任务号创建独立工作区。 */
    @PostMapping("/worktrees")
    public R<WorktreeService.WorktreeResult> createWorktree(@RequestBody CreateWorktreeRequest req) {
        return R.ok(worktreeService.create(req.projectPath(), req.taskNo(), req.baseBranch(),
                req.createBranch() == null || req.createBranch()));
    }

    /** 清理任务工作区。force=false 时若有未提交改动会被拒绝。 */
    @DeleteMapping("/worktrees")
    public R<Void> removeWorktree(@RequestParam String projectPath,
                                  @RequestParam String taskNo,
                                  @RequestParam(defaultValue = "false") boolean force) {
        worktreeService.remove(projectPath, taskNo, force);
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
