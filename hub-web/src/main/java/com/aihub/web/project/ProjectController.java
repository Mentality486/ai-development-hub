package com.aihub.web.project;

import com.aihub.common.R;
import com.aihub.project.entity.HubProject;
import com.aihub.project.entity.ProjectConfig;
import com.aihub.project.service.ProjectService;
import com.aihub.project.service.WslPath;
import com.aihub.system.audit.entity.AuditLog;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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

    public ProjectController(ProjectService projectService,
                             com.aihub.system.audit.AuditService audit) {
        this.projectService = projectService;
        this.audit = audit;
    }

    @GetMapping
    public R<List<HubProject>> list() {
        return R.ok(projectService.list());
    }

    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        HubProject p = projectService.getById(id);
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
        projectService.delete(id);
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_PROJECT, String.valueOf(id),
                "删除项目注册记录 #" + id + "（磁盘目录未改动）");
        // 删的只是注册记录，磁盘上的代码保留 —— 这一点必须说清
        return R.ok(null, "已删除注册记录（磁盘上的项目目录未改动）");
    }

    /** 探查目录实况：存在性、是否 git 仓库、有没有 pom.xml / package.json。 */
    @GetMapping("/{id}/probe")
    public R<Map<String, Object>> probe(@PathVariable Long id) {
        return R.ok(projectService.probe(id));
    }

    @GetMapping("/types")
    public R<List<String>> types() {
        return R.ok(WslPath.supportedTypes());
    }

    @PostMapping("/{id}/configs")
    public R<Void> setConfig(@PathVariable Long id, @RequestBody ConfigRequest req) {
        projectService.setConfig(id, req.key(), req.value(), req.type(), req.description());
        return R.ok(null, "已保存");
    }

    @DeleteMapping("/{id}/configs/{key}")
    public R<Void> deleteConfig(@PathVariable Long id, @PathVariable String key) {
        projectService.deleteConfig(id, key);
        return R.ok(null, "已删除");
    }

    /** 配置项表单。用 record 而不是 Map，让字段意图明确、能被校验。 */
    public record ConfigRequest(String key, String value, String type, String description) {
    }
}
