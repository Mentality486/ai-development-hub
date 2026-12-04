package com.aihub.project.service;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.project.entity.HubProject;
import com.aihub.project.entity.ProjectConfig;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.project.mapper.ProjectConfigMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
/**
 * 项目注册与配置。
 *
 * <p>三条真实约束，都体现在代码里：
 * <ol>
 *   <li><b>路径必须是 WSL 原生 Linux 路径</b> —— 见 {@link WslPath}；</li>
 *   <li><b>同一路径只能注册一次</b> —— 否则两个项目抢同一个工作副本，改动互相污染；</li>
 *   <li><b>注册时不做"路径必须存在"的强校验，但要如实报告</b> —— 用户可能先注册再 clone。
 *       所以提供一个 {@code probe} 把"目录在不在、是不是 git 仓库、有没有 pom.xml"
 *       如实查出来给人看，而不是在保存时一刀切拒绝。</li>
 * </ol>
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    private final HubProjectMapper projectMapper;
    private final ProjectConfigMapper configMapper;

    /**
     * 团队长判定。
     *
     * <p>可选注入：{@code hub-project} 的单测里没有 hub-system 的 bean。
     * 拿不到时退回 {@link com.aihub.common.TeamLeadReader#NONE}，
     * 也就是"所有人都不是团队长"—— 这是<b>收紧</b>方向，不会因为缺 bean 而放开权限。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.TeamLeadReader>
            teamLeadProvider;

    public ProjectService(HubProjectMapper projectMapper, ProjectConfigMapper configMapper,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.TeamLeadReader>
                                  teamLeadProvider) {
        this.projectMapper = projectMapper;
        this.configMapper = configMapper;
        this.teamLeadProvider = teamLeadProvider;
    }

    private com.aihub.common.TeamLeadReader teamLeadReader() {
        com.aihub.common.TeamLeadReader r = teamLeadProvider == null
                ? null : teamLeadProvider.getIfAvailable();
        return r == null ? com.aihub.common.TeamLeadReader.NONE : r;
    }

    /**
     * 这个人能不能用这个项目：派活、看配置、开工作区都以它为准。
     *
     * <p><b>为什么要有这一个集中判断</b>：可见范围的判断原本散在
     * {@code ProjectController.list}、{@code ChannelTaskRouter.visibleProjects}、
     * {@code IdentityService.projectDigestText} 三处，每处写法略有差别。
     * 列表页按人裁剪了、提示词按人裁剪了，但"按 id 直接取详情"和"建任务时传 projectId"
     * 这两条路径谁都没查 —— 实测把 projectId 从 1 改成 2 就能在别人的项目里派活。
     * 判断只写一遍，才不会有第四次遗漏。
     *
     * <p>规则：
     * <ul>
     *   <li>团队长：全部项目；</li>
     *   <li>普通成员：自己负责的 + 公共项目（{@code ownerUserId} 为 null）；</li>
     *   <li>{@code userId} 为 null（未绑定账号的微信身份 / 共享口令入口）：
     *       只给公共项目 —— 这类身份背后没有真实的人，"他能改哪个仓库"没有依据。</li>
     * </ul>
     *
     * @return 可用返回项目本身（省得调用方再查一次），不可用返回 null
     */
    public HubProject accessible(Long userId, Long projectId) {
        if (projectId == null) {
            return null;
        }
        HubProject p = projectMapper.selectById(projectId);
        if (p == null) {
            return null;
        }
        if (userId == null) {
            return p.getOwnerUserId() == null ? p : null;
        }
        if (teamLeadReader().isTeamLead(userId)) {
            return p;
        }
        if (p.getOwnerUserId() == null || p.getOwnerUserId().equals(userId)) {
            return p;
        }
        return null;
    }

    /**
     * 与 {@link #accessible} 同义，但不可用时直接抛错。
     *
     * <p>给写操作用：拒绝时必须说出来，不能静默当成"项目不存在"——
     * 那会让用户以为是路径写错了，反复重试。
     */
    public HubProject requireAccessible(Long userId, Long projectId, String who) {
        HubProject p = accessible(userId, projectId);
        if (p != null) {
            return p;
        }
        HubProject exist = projectId == null ? null : projectMapper.selectById(projectId);
        if (exist == null) {
            throw new BusinessException(ErrorCode.PROJECT_NOT_FOUND,
                    "项目不存在：" + projectId);
        }
        throw new BusinessException(ErrorCode.FORBIDDEN,
                "「" + exist.getName() + "」不由" + who + "负责，不能在这个项目里操作。"
                        + "要在这里干活，请找团队长把项目交给你，或让负责人自己来");
    }

    /**
     * 按本地路径校验归属。
     *
     * <p>给"运维接口收路径字符串"那类场景用（{@code /api/runtime/worktrees} 收的是
     * {@code projectPath} 而不是 id）。不能直接拿路径当凭据 —— 实测普通成员传
     * {@code /home/wangchong/projects/mgiot-pms} 就能给别人项目建工作区、开分支。
     *
     * <p>路径没注册成项目时也拒绝：未注册的目录不在任何人的可见范围里，
     * 放行等于"只要知道路径就能操作"。
     */
    public HubProject requireAccessibleByPath(Long userId, String localPath, String who) {
        String path = localPath == null ? "" : localPath.trim();
        if (path.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "projectPath 不能为空");
        }
        HubProject p = projectMapper.selectByPath(path);
        if (p == null) {
            throw new BusinessException(ErrorCode.PROJECT_NOT_FOUND,
                    "这个目录没有注册成项目：" + path + "。请先在「项目管理」里注册它。");
        }
        return requireAccessible(userId, p.getId(), who);
    }

    public List<HubProject> list() {        return projectMapper.selectAll();
    }

    /**
     * 某个用户能看到的项目：自己负责的 + 公共的。
     *
     * <p>和 {@link HubProjectMapper#selectActiveForUser} 的区别是这里不过滤
     * ACTIVE —— 项目中心要能看到自己名下已归档的项目，否则"归档"就等于"消失"。
     */
    public List<HubProject> listForUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        List<HubProject> out = new java.util.ArrayList<>();
        for (HubProject p : projectMapper.selectByOwner(userId)) {
            out.add(p);
        }
        for (HubProject p : projectMapper.selectAll()) {
            if (p.getOwnerUserId() == null && out.stream().noneMatch(x -> x.getId().equals(p.getId()))) {
                out.add(p);
            }
        }
        out.sort(java.util.Comparator.comparing(HubProject::getId));
        return out;
    }

    /** 改项目负责人。null 表示收回成公共项目（所有人都能用）。 */
    @Transactional
    public HubProject setOwner(Long projectId, Long ownerUserId) {
        HubProject p = getById(projectId);
        projectMapper.updateOwner(projectId, ownerUserId);
        p.setOwnerUserId(ownerUserId);
        log.info("项目 {}（id={}）负责人改为 {}", p.getProjectNo(), projectId, ownerUserId);
        return p;
    }

    public HubProject getById(Long id) {
        HubProject p = projectMapper.selectById(id);
        if (p == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "项目不存在: " + id);
        }
        return p;
    }

    public List<ProjectConfig> configs(Long projectId) {
        return configMapper.selectByProject(projectId);
    }

    /**
     * 新建或更新。
     *
     * @param req 表单内容；id 为空表示新建
     */
    @Transactional
    public HubProject save(HubProject req) {
        validate(req);

        String path = WslPath.normalize(req.getLocalPath());
        req.setLocalPath(path);

        // 同路径不能注册两次
        HubProject byPath = projectMapper.selectByPath(path);
        if (byPath != null && !byPath.getId().equals(req.getId())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "该路径已被项目【" + byPath.getName() + "】占用（编号 " + byPath.getProjectNo()
                            + "）。同一个工作副本只能属于一个项目，否则两个项目的改动会互相污染");
        }

        HubProject byNo = projectMapper.selectByNo(req.getProjectNo());
        if (byNo != null && !byNo.getId().equals(req.getId())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "项目编号 " + req.getProjectNo() + " 已被占用。编号用于任务命名和 Worktree 目录名，必须唯一");
        }

        fillDefaults(req);

        if (req.getId() == null) {
            projectMapper.insert(req);
            log.info("项目已注册: {} ({}) 路径={}", req.getName(), req.getProjectNo(), req.getLocalPath());
        } else {
            // updateById 会跳过 null 字段 —— 这里正好需要这个语义：
            // 表单没传的字段保持原值，不会被误清空。
            projectMapper.updateById(req);
            log.info("项目已更新: {} ({})", req.getName(), req.getProjectNo());
        }
        return projectMapper.selectById(req.getId());
    }

    private void validate(HubProject req) {
        if (req.getProjectNo() == null || req.getProjectNo().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "项目编号不能为空");
        }
        if (!req.getProjectNo().matches("[A-Za-z0-9_-]{1,32}")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "项目编号只能包含字母、数字、下划线和短横线（会用作目录名）");
        }
        if (req.getName() == null || req.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "项目名称不能为空");
        }
        if (req.getLocalPath() == null || req.getLocalPath().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "项目本地路径不能为空");
        }
        // 路径校验抛的是 IllegalArgumentException，这里统一翻译成业务异常，
        // 让前端拿到的错误码和其他校验失败一致
        try {
            WslPath.normalize(req.getLocalPath());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, e.getMessage());
        }
        if (req.getProjectType() != null && !WslPath.supportedTypes().contains(req.getProjectType())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不支持的项目类型：" + req.getProjectType() + "，可选 " + WslPath.supportedTypes());
        }
    }

    private void fillDefaults(HubProject req) {
        if (req.getStatus() == null || req.getStatus().isBlank()) {
            req.setStatus(HubProject.STATUS_ACTIVE);
        }
        if (req.getProjectType() == null || req.getProjectType().isBlank()) {
            req.setProjectType(HubProject.TYPE_JAVA_MAVEN);
        }
        if (req.getDefaultBranch() == null || req.getDefaultBranch().isBlank()) {
            req.setDefaultBranch("main");
        }
        // 构建/测试命令留空时按类型补默认值。
        // 不覆盖用户已填的 —— 需求模块八明确要求"项目有特殊 Profile 时优先遵守项目配置"。
        if (req.getBuildCommand() == null || req.getBuildCommand().isBlank()) {
            req.setBuildCommand(WslPath.defaultBuildCommand(req.getProjectType()));
        }
        if (req.getTestCommand() == null || req.getTestCommand().isBlank()) {
            req.setTestCommand(WslPath.defaultTestCommand(req.getProjectType()));
        }
        if (req.getId() == null) {
            req.setTaskTotal(0);
            req.setTaskSuccess(0);
        }
    }

    /**
     * 探查项目目录的实际状态。
     *
     * <p>注册时不强制目录存在（可能先注册再 clone），但要能如实回答"它现在到底能不能干活"。
     * 返回的每项都对应一个具体判断，前端直接展示，不需要再自己推。
     */
    public Map<String, Object> probe(Long id) {
        HubProject p = getById(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectNo", p.getProjectNo());
        m.put("localPath", p.getLocalPath());

        Path path = Path.of(p.getLocalPath());
        boolean exists = Files.isDirectory(path);
        m.put("exists", exists);
        if (!exists) {
            m.put("gitRepo", false);
            m.put("hasPom", false);
            m.put("hasPackageJson", false);
            m.put("message", "目录不存在。如果是还没 clone，先执行 git clone 到该路径再回来重新探查");
            return m;
        }

        // .git 可能是目录（普通仓库）也可能是文件（worktree / submodule）
        boolean gitRepo = Files.exists(path.resolve(".git"));
        m.put("gitRepo", gitRepo);
        m.put("hasPom", Files.exists(path.resolve("pom.xml")));
        m.put("hasPackageJson", Files.exists(path.resolve("package.json")));
        m.put("hasRulesFile", p.getRulesFile() != null && Files.exists(Path.of(p.getRulesFile())));

        // 单体多模块项目根目录可能没有 pom.xml（实测明景 PMS 就是），
        // 所以要顺手看看一级子目录，避免误报"不是 Maven 项目"
        if (!(Boolean) m.get("hasPom")) {
            List<String> subModules = new ArrayList<>();
            try (var stream = Files.list(path)) {
                stream.filter(Files::isDirectory)
                        .filter(d -> Files.exists(d.resolve("pom.xml")))
                        .forEach(d -> subModules.add(d.getFileName().toString()));
            } catch (Exception e) {
                log.debug("列目录失败: {}", e.getMessage());
            }
            m.put("subModulesWithPom", subModules);
        }
        m.put("message", "目录存在");
        return m;
    }

    /**
     * 删除项目。
     *
     * <p>只删注册记录与配置，<b>不动磁盘上的代码</b>。理由：删一行数据库记录是可恢复的，
     * 删一个真实工作副本不是。要给用户留后悔的余地。
     */
    @Transactional
    public void delete(Long id) {
        HubProject p = getById(id);
        configMapper.deleteByProject(id);
        projectMapper.deleteById(id);
        log.warn("项目已删除注册记录（磁盘目录保留）: {} ({}) 路径={}",
                p.getName(), p.getProjectNo(), p.getLocalPath());
    }

    @Transactional
    public void setConfig(Long projectId, String key, String value, String type, String description) {
        getById(projectId);
        ProjectConfig exist = configMapper.selectByKey(projectId, key);
        if (exist == null) {
            ProjectConfig c = new ProjectConfig();
            c.setProjectId(projectId);
            c.setConfigKey(key);
            c.setConfigValue(value);
            c.setValueType(type == null || type.isBlank() ? ProjectConfig.TYPE_STRING : type);
            c.setDescription(description);
            configMapper.insert(c);
        } else {
            exist.setConfigValue(value);
            if (type != null && !type.isBlank()) {
                exist.setValueType(type);
            }
            if (description != null) {
                exist.setDescription(description);
            }
            // updateById 跳过 null：这里 configValue 允许被设成 null（表示"删除这一项"），
            // 但调用方要表达"删除"应该走 deleteConfig
            configMapper.updateById(exist);
        }
    }

    @Transactional
    public void deleteConfig(Long projectId, String key) {
        ProjectConfig exist = configMapper.selectByKey(projectId, key);
        if (exist != null) {
            configMapper.deleteById(exist.getId());
        }
    }

    /**
     * 项目级执行策略的默认值。
     *
     * <p>对应需求"模块七 默认允许/禁止"那一节，这里给出可配置的开关。
     *
     * <p><b>{@code allowMergeMain} 为什么从 false 改成 true</b>：这个开关最初的含义是
     * "允许 Agent 自动合并到主分支"，那时候没有合并代码，打开它等于放行 Agent 自己做
     * {@code git merge}，默认关是正确的。现在它管的是交付完成后由系统执行的
     * <em>快进合并回本项目配置的默认分支</em>（见 {@code WorktreeService.mergeBack}）——
     * 只 {@code --ff-only}、目标分支取 {@code hub_project.default_branch}、合不进就
     * 一个字都不改。默认关掉的结果是每个任务都记 SKIPPED、改完的代码永远留在任务分支上
     * （那正是改造前的问题）。所以默认打开，仍然可以按项目关掉。
     */
    public Map<String, Boolean> executionPolicy(Long projectId) {
        Map<String, Boolean> policy = new LinkedHashMap<>();
        policy.put("useWorktree", true);
        policy.put("allowLocalCommit", true);
        policy.put("allowPush", false);
        policy.put("allowMergeMain", true);
        policy.put("allowDeploy", false);

        for (ProjectConfig c : configMapper.selectByProject(projectId)) {
            if (policy.containsKey(c.getConfigKey())) {
                policy.put(c.getConfigKey(), c.asBoolean());
            }
        }
        return policy;
    }
}
