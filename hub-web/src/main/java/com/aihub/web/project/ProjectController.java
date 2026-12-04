package com.aihub.web.project;

import com.aihub.common.R;
import com.aihub.project.entity.HubProject;
import com.aihub.project.entity.ProjectConfig;
import com.aihub.project.service.DirBrowser;
import com.aihub.project.service.ProjectCloneService;
import com.aihub.project.service.ProjectService;
import com.aihub.project.service.WslPath;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.task.mapper.HubTaskMapper;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目管理接口。
 *
 * <p>对应需求"模块六 项目管理中心"与核心接口设计里的 {@code /api/projects} 一组。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private final ProjectService projectService;
    private final com.aihub.system.audit.AuditService audit;
    private final com.aihub.system.user.UserService userService;
    /** 只用来现算项目的任务量与成功数，见 {@link #fillTaskCounters}。 */
    private final HubTaskMapper taskMapper;
    /** 「注册项目」表单里的目录选择器，见 {@link DirBrowser}。 */
    private final DirBrowser dirBrowser;
    /** 从远端克隆到本地路径，见 {@link ProjectCloneService}。 */
    private final ProjectCloneService cloneService;

    public ProjectController(ProjectService projectService,
                             com.aihub.system.audit.AuditService audit,
                             com.aihub.system.user.UserService userService,
                             HubTaskMapper taskMapper,
                             DirBrowser dirBrowser,
                             ProjectCloneService cloneService) {
        this.projectService = projectService;
        this.audit = audit;
        this.userService = userService;
        this.taskMapper = taskMapper;
        this.dirBrowser = dirBrowser;
        this.cloneService = cloneService;
    }

    /**
     * 项目列表。
     *
     * <p>团队长看全部；普通成员看"自己负责的 + 公共的"。口径与
     * {@code IdentityService.projectDigestText} 完全一致 —— 两处必须是同一套判断，
     * 否则会出现「页面上看不到、小明的提示词里却有」这种自相矛盾：
     * 用户看不见那个项目，小明却能拿它去开 worktree。
     */
    @GetMapping
    public R<List<HubProject>> list() {
        Long me = com.aihub.web.security.WhoAmI.userId();
        List<HubProject> items = (me == null || userService.isTeamLead(me))
                ? projectService.list()
                : projectService.listForUser(me);
        return R.ok(fillTaskCounters(items));
    }

    /**
     * 把任务量与成功数填进项目对象。
     *
     * <p>库里的 {@code hub_project.task_total / task_success} 是不可信的：
     * 维护它们的那两个 mapper 方法从来没被调用过，两列一直是 0，
     * 页面就显示「任务 0/0」。这里改成从 hub_task 现算一次，
     * 一次查询覆盖全部项目，避免 N+1。
     *
     * <p>没有顺手删掉那两列：老数据、备份脚本、外部报表可能还在读它们，
     * 而且删列是不可回滚的迁移。留着但不再作为显示依据。
     */
    private List<HubProject> fillTaskCounters(List<HubProject> items) {
        if (items == null || items.isEmpty()) {
            return items == null ? List.of() : items;
        }
        Map<Long, int[]> stat = new HashMap<>();
        for (Map<String, Object> row : taskMapper.countByProject()) {
            Object pid = row.get("pid");
            Object total = row.get("total");
            Object ok = row.get("ok");
            if (pid instanceof Number p) {
                stat.put(p.longValue(), new int[]{
                        total instanceof Number t ? t.intValue() : 0,
                        ok instanceof Number o ? o.intValue() : 0
                });
            }
        }
        for (HubProject p : items) {
            int[] v = stat.get(p.getId());
            p.setTaskTotal(v == null ? 0 : v[0]);
            p.setTaskSuccess(v == null ? 0 : v[1]);
        }
        return items;
    }

    /**
     * 项目详情：项目本身 + 配置 + 执行策略。
     *
     * <p>必须校验归属。列表按人裁剪了，但详情是按 id 直取的 ——
     * 不改这里，把 url 里的 1 换成 2 就能读到别人项目的完整配置，
     * 包括 build/test 命令和规则文件路径，而列表上依然是"只有我那个"。
     */
    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        HubProject p = requireAccessible(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("project", p);
        m.put("configs", projectService.configs(id));
        // 执行策略随详情一起给，前端不用再发一次请求
        m.put("policy", projectService.executionPolicy(id));
        return R.ok(m);
    }

    @PostMapping
    public R<HubProject> create(@RequestBody HubProject req) {
        // 新建时不接受客户端指定 id，避免"新建"其实是覆盖
        req.setId(null);
        HubProject p = projectService.save(req);
        // 注册项目 = 把一块磁盘目录授权给 Agent 读写，这是权限边界的变更
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_PROJECT, p.getProjectNo(),
                "注册项目 " + p.getName() + "（" + p.getLocalPath() + "）");
        return R.ok(p, "项目已注册");
    }

    @PutMapping("/{id}")
    public R<HubProject> update(@PathVariable Long id, @RequestBody HubProject req) {
        req.setId(id);
        HubProject p = projectService.save(req);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_PROJECT, p.getProjectNo(),
                "修改项目配置 " + p.getName(),
                "路径：" + p.getLocalPath() + "；构建：" + p.getBuildCommand());
        return R.ok(p, "已保存");
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        requireManage(id);
        projectService.delete(id);
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_PROJECT, String.valueOf(id),
                "删除项目注册记录 #" + id + "（磁盘目录未改动）");
        // 删的只是注册记录，磁盘上的代码保留 —— 这一点必须说清
        return R.ok(null, "已删除注册记录（磁盘上的项目目录未改动）");
    }

    /** 探查目录实况：存在性、是否 git 仓库、有没有 pom.xml / package.json。 */
    @GetMapping("/{id}/probe")
    public R<Map<String, Object>> probe(@PathVariable Long id) {
        requireAccessible(id);
        return R.ok(projectService.probe(id));
    }

    @GetMapping("/types")
    public R<List<String>> types() {
        return R.ok(WslPath.supportedTypes());
    }

    /**
     * 列目录，给「注册项目」的目录选择器用。
     *
     * <p>{@code path} 为空表示从主目录开始。只能看主目录之下 ——
     * 详见 {@link DirBrowser} 顶部对范围限制的说明。
     */
    @GetMapping("/fs")
    public R<Map<String, Object>> browse(@RequestParam(required = false) String path) {
        return R.ok(dirBrowser.browse(path));
    }

    /**
     * 把 Git 远程仓库克隆到本地路径。
     *
     * <p>立刻返回任务 id，克隆在后台线程跑 —— 真实仓库动辄几十秒，
     * 同步做必然撞上前端 15 秒超时，用户看到失败但其实成功了。
     * 前端拿 id 去轮询 {@link #cloneState}。
     */
    @PostMapping("/clone")
    public R<Map<String, Object>> clone(@RequestBody CloneRequest req) {
        requireCloneAllowed();
        String id = cloneService.startClone(req.gitUrl(), req.localPath(), req.branch());
        audit.ok(AuditLog.ACTION_EXECUTE, AuditLog.TARGET_PROJECT, "-",
                "克隆仓库 " + req.gitUrl() + " → " + req.localPath());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        return R.ok(m, "已开始克隆");
    }

    /** 查克隆进度与日志。 */
    @GetMapping("/clone/{id}")
    public R<ProjectCloneService.CloneState> cloneState(@PathVariable String id) {
        return R.ok(cloneService.state(id));
    }

    /**
     * 谁能克隆。
     *
     * <p>克隆 = 在服务器磁盘上凭空写出一份代码，比"改项目配置"更进一步，
     * 所以要求 {@code project:manage}。这个权限在拦截器里已经拦了一次，
     * 这里再判一次是因为路径里 {@code /api/projects/clone} 会匹配到
     * {@code /api/projects} 的前缀规则 —— 显式写出来，将来调整拦截器规则时
     * 不会把这道门顺手放开。
     */
    private void requireCloneAllowed() {
        Long me = com.aihub.web.security.WhoAmI.userId();
        if (me == null) {
            // 无登录态是 /v1 共享口令那条链路，它没有 handle 注册项目的入口
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.UNAUTHORIZED,
                    "注册项目需要登录后操作");
        }
        if (!userService.hasPermission(me, "project:manage")) {
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.FORBIDDEN,
                    "需要「project:manage」权限才能克隆仓库");
        }
    }

    /** 克隆请求体。 */
    public record CloneRequest(String gitUrl, String localPath, String branch) {
    }

    @PostMapping("/{id}/configs")
    public R<Void> setConfig(@PathVariable Long id, @RequestBody ConfigRequest req) {
        requireManage(id);
        projectService.setConfig(id, req.key(), req.value(), req.type(), req.description());
        return R.ok(null, "已保存");
    }

    /**
     * 改项目负责人。
     *
     * <p>body 里 {@code ownerUserId} 传 null 表示收回成公共项目 ——
     * 用 {@code @RequestBody Map} 而不是 record，正是为了能区分
     * "没传这个字段"和"明确传了 null"：前者不该把归属清掉。
     */
    @PostMapping("/{id}/owner")
    public R<HubProject> setOwner(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        // 只有团队长能改归属。
        //
        // 光靠 project:manage 不够：OPERATOR 也有这个权限，于是任何成员都能
        // 把任意项目改到自己名下 —— 归属本身就是可见范围的开关，能改归属
        // 等于能给自己发权限。实测过：李卓壮（OPERATOR）一次 POST 就把
        // 项目 1 的负责人改成了自己。
        Long me = com.aihub.web.security.WhoAmI.userId();
        if (me == null || !userService.isTeamLead(me)) {
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.FORBIDDEN,
                    "只有团队长能改项目负责人。需要把某个项目交给你负责，请找团队长。");
        }
        Long owner = null;
        if (req.containsKey("ownerUserId") && req.get("ownerUserId") != null) {
            Object v = req.get("ownerUserId");
            if (v instanceof Number n) {
                owner = n.longValue();
            } else {
                try {
                    owner = Long.valueOf(String.valueOf(v).trim());
                } catch (NumberFormatException e) {
                    throw new com.aihub.common.BusinessException(
                            com.aihub.common.ErrorCode.PARAM_INVALID,
                            "负责人 id 不是合法的数字：" + v);
                }
            }
        }
        HubProject p = projectService.setOwner(id, owner);
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_PROJECT, p.getProjectNo(),
                "项目 " + p.getName() + " 的负责人改为 " + (owner == null ? "公共（所有人可用）" : owner));
        return R.ok(p, owner == null ? "已收回为公共项目" : "已指定负责人");
    }

    @DeleteMapping("/{id}/configs/{key}")
    public R<Void> deleteConfig(@PathVariable Long id, @PathVariable String key) {
        projectService.deleteConfig(id, key);
        return R.ok(null, "已删除");
    }

    /** 配置项表单。用 record 而不是 Map，让字段意图明确、能被校验。 */
    public record ConfigRequest(String key, String value, String type, String description) {
    }

    // ------------------------------------------------------------------ 归属校验

    /**
     * 能不能看这个项目。
     *
     * <p>团队长与无登录态（/v1 共享口令）放行；普通成员只放行"自己负责的"与"公共的"。
     * 口径必须与 {@link #list()} 一致：列表里能点进去，详情就得能打开；
     * 列表里没有的，改个 url 也打不开。
     */
    private HubProject requireAccessible(Long id) {
        HubProject p = projectService.getById(id);
        Long me = com.aihub.web.security.WhoAmI.userId();
        if (me == null || userService.isTeamLead(me)) {
            return p;
        }
        Long owner = p.getOwnerUserId();
        if (owner != null && !owner.equals(me)) {
            // 用 NOT_FOUND 而不是 FORBIDDEN：告诉对方"这个 id 存在但你没权限"
            // 等于确认了这个项目存在，而项目编号是连续的，一试就全知道
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.PROJECT_NOT_FOUND,
                    "项目不存在，或它不归你负责。");
        }
        return p;
    }

    /**
     * 能不能改这个项目。
     *
     * <p>比"能看"再进一步：公共项目只有团队长能动。否则任何成员都能改
     * 公共项目的构建命令 —— 那等于让所有人的任务都用他写的命令跑。
     */
    private void requireManage(Long id) {
        HubProject p = requireAccessible(id);
        Long me = com.aihub.web.security.WhoAmI.userId();
        if (me == null || userService.isTeamLead(me)) {
            return;
        }
        if (p.getOwnerUserId() == null) {
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.FORBIDDEN,
                    "「" + p.getName() + "」是公共项目，只有团队长能改它的配置。"
                            + "需要改的话请找团队长，或让他把项目交给你负责。");
        }
    }
}
