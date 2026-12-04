package com.aihub.web.system;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.R;
import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.system.entity.SysRole;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysRoleMapper;
import com.aihub.system.user.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 用户、角色、权限管理。
 *
 * <p>操作人一律从登录态取，不接受前端自称 —— 否则审计日志谁都能写成别人。
 */
@RestController
@RequestMapping("/api/users")
@lombok.extern.slf4j.Slf4j
public class UserController {

    private final UserService userService;
    private final SysRoleMapper roleMapper;
    private final AuditService audit;

    /**
     * AI 身份。
     *
     * <p>只用来在新建账号时顺手把它的 AI 总管建出来（并定下名字）。
     * 别的用户管理操作都不碰它 —— 改名字属于"用户对自己 AI 的动作"，
     * 走 {@code /api/identity/name}，那条路径会连带改人格文件里的自称。
     */
    private final com.aihub.system.identity.IdentityService identityService;

    /**
     * 删账号时的关联数据清理。
     *
     * <p>{@code hub-system} 不依赖 channel / project / task / memory 那四个模块
     * （依赖方向反过来），所以这套清理只能放在本层编排 —— 见
     * {@link AccountPurgeService} 的类注释。
     */
    private final AccountPurgeService purgeService;

    public UserController(UserService userService, SysRoleMapper roleMapper, AuditService audit,
                          com.aihub.system.identity.IdentityService identityService,
                          AccountPurgeService purgeService) {
        this.userService = userService;
        this.roleMapper = roleMapper;
        this.audit = audit;
        this.identityService = identityService;
        this.purgeService = purgeService;
    }

    // ---------------------------------------------------------------- 当前登录者

    /**
     * 我是谁、我有什么权限。
     *
     * <p>前端靠这个决定菜单显不显示。注意：这只是"别让人点到会失败的按钮"，
     * 真正的拦截必须在后端做 —— 前端隐藏不等于安全。
     */
    @GetMapping("/me")
    public R<Map<String, Object>> me() {
        LoginUser me = requireLogin();
        List<String> roleCodes = roleMapper.selectCodesByUserId(me.id());
        List<String> perms = userService.permissionsOf(me.id());
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("id", me.id());
        body.put("username", me.username());
        body.put("roleCodes", roleCodes);
        body.put("permissions", perms);
        body.put("admin", roleCodes.contains(SysRole.ADMIN));
        // 团队长身份同时给出来：前端要据此决定「用户与角色」页显示全团队还是只有自己，
        // 以及操作列里那些按钮要不要出现。真正的拦截仍在后端。
        body.put("teamLead", userService.isTeamLead(me.id()));
        // 前端据此弹「必须先改密码」的框。用 HashMap 而不是 Map.of：
        // Map.of 不接受 null 值，而 mustChangePassword 在老数据里可能为 null。
        body.put("mustChangePassword", userService.mustChangePassword(me.id()));
        /*
         * 我自己那个 AI 总管叫什么。
         *
         * 左侧菜单要显示「跟小北说话」而不是写死的「跟小明说话」—— 每个人给自己的
         * 助手起了不同名字，菜单还写死一个名字，等于天天提醒他"那不是你的"。
         *
         * 这里顺带做了懒建（首次登录就把身份建出来），取不到就返回 null，
         * 前端退回中性文案「跟你的 AI 说话」。不让这一项失败拖垮整个 /me ——
         * 那是登录后第一个请求，挂了会整站白屏。
         */
        String aiName = null;
        try {
            aiName = identityService.forUser(me.id()) == null
                    ? null : identityService.forUser(me.id()).getName();
        } catch (RuntimeException e) {
            log.warn("读取用户 {} 的 AI 名字失败：{}", me.username(), e.getMessage());
        }
        body.put("aiName", aiName);
        return R.ok(body);
    }

    // ---------------------------------------------------------------- 用户

    @GetMapping
    public R<List<Map<String, Object>>> list() {
        LoginUser me = requireLogin();
        // 团队长看全部，普通成员只看自己 —— 口径在 UserService.list(viewerId)
        return R.ok(userService.list(me.id()));
    }

    /**
     * 选人用的精简列表：所有人（只含 id、姓名、账号、是否团队长）。
     *
     * <p><b>为什么不能复用 {@code GET /api/users}</b>：那个按可见范围裁剪，
     * 普通成员只能拿到自己 —— 于是"项目负责人"下拉里除了自己谁都没有，
     * 页面上看起来像"系统里只有我一个人"。而这里返回的是"人可以是谁"，
     * 不是"谁能被管理"，字段已经砍到只剩展示姓名所需的那几个。
     *
     * <p>刻意不含手机号、备注、角色、状态：那些是 {@code /api/users} 的事。
     */
    @GetMapping("/picker")
    public R<List<Map<String, Object>>> picker() {
        requireLogin();
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (SysUser u : userService.listForPicker()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", u.getId());
            m.put("username", u.getUsername());
            m.put("displayName", u.getDisplayName());
            m.put("teamLead", Boolean.TRUE.equals(u.getTeamLead()));
            items.add(m);
        }
        return R.ok(items);
    }

    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        LoginUser me = requireLogin();
        // 列表按可见范围裁剪了，单条详情也得跟着裁 —— 否则把 id 从 5 改成 1
        // 就能拿到别人的手机号和角色，列表上依然是"只有自己"。
        if (!me.id().equals(id) && !userService.isTeamLead(me.id())) {
            throw new com.aihub.common.BusinessException(
                    com.aihub.common.ErrorCode.FORBIDDEN,
                    "只能查看自己的资料。要看别人的，需要团队长身份。");
        }
        return R.ok(userService.detail(id));
    }

    @PostMapping
    public R<Map<String, Object>> create(@Valid @RequestBody CreateReq req) {
        LoginUser me = requireLogin();
        SysUser u = userService.create(req.getUsername(), req.getPassword(), req.getDisplayName(),
                req.getPhone(), req.getRemark(), req.getRoleCodes());

        /*
         * 顺手把新账号的 AI 总管建出来，并把名字一起定掉。
         *
         * 为什么在控制器里做：{@code IdentityService} 在 hub-system 里，
         * 但 {@code UserService} 不该反向依赖它（身份是"上层概念"，用户才是底账），
         * 而且建号时抛异常不该把账号一起回滚 —— 账号建成了、AI 名字撞了，
         * 应该让管理员改个名字，而不是让他重填整张表单。
         *
         * 所以下面整段都吞异常只记警告：账号已经可用，AI 名字留空的话
         * 用户第一次进「AI 身份」页时还会按默认名懒建一个，不算失败。
         */
        String aiName = null;
        String wanted = req.getAiName() == null ? "" : req.getAiName().trim();
        /*
         * 无论管理员填没填，都要把身份建出来：
         * 留空时不建，用户第一次进「AI 身份」页才懒建，中间这段时间 /users/me
         * 拿到的 aiName 是 null，菜单显示「跟你的 AI 说话」—— 看起来像没生效。
         *
         * 撞名时退一步用默认名再试一次：账号已经建好了，此时让整张表单失败
         * 对管理员毫无帮助，他会以为"用户名重复"之类的别的问题。
         */
        try {
            aiName = identityService.ensureForUser(u.getId(),
                    wanted.isEmpty() ? null : wanted).getName();
        } catch (RuntimeException e) {
            log.warn("为新用户 {} 用名字「{}」建 AI 身份失败：{}", u.getUsername(), wanted, e.getMessage());
            try {
                aiName = identityService.ensureForUser(u.getId(), null).getName();
                log.info("新用户 {} 改用默认 AI 名「{}」", u.getUsername(), aiName);
            } catch (RuntimeException e2) {
                log.warn("新用户 {} 的 AI 身份仍未建出：{}", u.getUsername(), e2.getMessage());
            }
        }

        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_USER, u.getUsername(),
                "新增用户 " + u.getUsername() + "（" + u.getDisplayName() + "），角色 " + req.getRoleCodes()
                        + (aiName == null ? "" : "，AI 总管叫「" + aiName + "」"),
                "操作人 " + me.username());
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("id", u.getId());
        body.put("username", u.getUsername());
        body.put("aiName", aiName);
        return R.ok(body);
    }

    @PutMapping("/{id}")
    public R<Map<String, Object>> update(@PathVariable Long id, @RequestBody UpdateReq req) {
        LoginUser me = requireLogin();
        SysUser u = userService.update(id, req.getDisplayName(), req.getPhone(),
                req.getRemark(), req.getRoleCodes());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, u.getUsername(),
                "修改用户 " + u.getUsername() + "；角色 " + req.getRoleCodes(),
                "操作人 " + me.username());
        return R.ok(Map.of("id", u.getId(), "username", u.getUsername()));
    }

    @PostMapping("/{id}/status")
    public R<Map<String, Object>> setStatus(@PathVariable Long id, @RequestBody StatusReq req) {
        LoginUser me = requireLogin();
        SysUser u = userService.setStatus(id, Boolean.TRUE.equals(req.getActive()), me.id());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, u.getUsername(),
                (req.getActive() ? "启用用户 " : "停用用户 ") + u.getUsername(),
                "操作人 " + me.username());
        return R.ok(Map.of("id", u.getId(), "status", u.getStatus()));
    }

    /**
     * 设为 / 取消团队长。
     *
     * <p>单开一个端点而不是塞进 {@code PUT /{id}}：改团队长是<b>授权变更</b>，
     * 和改备注、改手机号不是一回事。混在资料表单里，一次手滑保存就会
     * 把一个人的可见范围放大到全团队，而这种变化在页面上只体现为一个勾选框。
     */
    @PostMapping("/{id}/team-lead")
    public R<Map<String, Object>> setTeamLead(@PathVariable Long id, @RequestBody TeamLeadReq req) {
        LoginUser me = requireLogin();
        boolean lead = Boolean.TRUE.equals(req.getTeamLead());
        SysUser u = userService.setTeamLead(id, lead, me.id());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, u.getUsername(),
                (lead ? "设为团队长：" : "取消团队长：") + u.getUsername(),
                "操作人 " + me.username());
        return R.ok(Map.of("id", u.getId(), "teamLead", Boolean.TRUE.equals(u.getTeamLead())));
    }

    @PostMapping("/{id}/reset-password")
    public R<Map<String, Object>> resetPassword(@PathVariable Long id) {
        LoginUser me = requireLogin();
        String temp = userService.resetPassword(id);
        Map<String, Object> view = userService.detail(id);
        Object name = view.get("username");
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, String.valueOf(name),
                "重置密码：" + name, "操作人 " + me.username());
        // 临时密码只在这里返回一次，不写进审计日志
        return R.ok(Map.of("username", name, "tempPassword", temp));
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        LoginUser me = requireLogin();
        // 先把名字取出来：账号一删就查不到了，而审计日志和返回提示都要用它
        Map<String, Object> view = userService.detail(id);
        Object name = view.get("username");

        /*
         * 一个事务清掉所有指着这个 id 的外部引用，再删账号本身。
         *
         * <p>以前这里只做了两件事（删 sys_user + 解绑微信），其余七八处
         * 指向 user_id 的地方（项目归属、任务发起人、会话归属、渠道 owner、
         * 个人记忆、AI 身份与人格文件）全部留着 —— 那些代码里没有外键，
         * 所以数据库不会拦，页面也看不出来。症状是"删了人，他的项目
         * 所有人都看不见了""新建一个同名的号，直接读到了前任的偏好"。
         * 逐条理由写在 {@link AccountPurgeService} 的类注释里。
         */
        Map<String, Object> purged = purgeService.purge(id, me.id());

        /*
         * 人格文件目录必须在事务提交之后删。
         *
         * <p>放进事务里的话，目录删完、事务在后面的步骤上回滚，
         * 库里那条身份又回来了，指向一个不存在的目录 —— 下次登录读不到人格文件，
         * 会用内置兜底人格静默顶上，用户只觉得"我的 AI 怎么变得不像它了"。
         */
        try {
            purgeService.purgeFiles(id);
        } catch (RuntimeException e) {
            // 库已经清干净了，目录残留不该让整个删除失败
            log.warn("删除用户 {} 的人格文件目录失败，库记录已清理：{}", id, e.getMessage());
        }

        StringBuilder detail = new StringBuilder("删除用户 ").append(name);
        appendIf(detail, purged, "channelUsers", "解绑微信 %d 个");
        appendIf(detail, purged, "channels", "释放微信号 %d 个");
        appendIf(detail, purged, "projects", "退回公共项目 %d 个");
        appendIf(detail, purged, "tasks", "历史任务移交 %d 个");
        appendIf(detail, purged, "conversations", "删除对话 %d 段");
        appendIf(detail, purged, "memories", "删除个人记忆 %d 条");
        appendIf(detail, purged, "identities", "删除 AI 身份 %d 个");
        appendIf(detail, purged, "providers", "接入点退回公用 %d 个");
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_USER, String.valueOf(name),
                detail.toString(), "操作人 " + me.username());
        return R.ok();
    }

    /** 只在条数大于 0 时把「做了什么 N 个」拼进审计描述。 */
    private static void appendIf(StringBuilder sb, Map<String, Object> m, String key, String fmt) {
        Object v = m.get(key);
        if (!(v instanceof Number n) || n.longValue() <= 0) {
            return;
        }
        sb.append("，").append(String.format(fmt, n.longValue()));
    }

    // ---------------------------------------------------------------- 自己改密码

    @PostMapping("/change-password")
    public R<Void> changePassword(@Valid @RequestBody ChangePwdReq req) {
        LoginUser me = requireLogin();
        userService.changePassword(me.id(), req.getOldPassword(), req.getNewPassword());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, me.username(),
                "修改自己的密码", null);
        return R.ok();
    }

    // ---------------------------------------------------------------- 角色与权限

    @GetMapping("/roles")
    public R<List<Map<String, Object>>> roles() {
        return R.ok(userService.roles());
    }

    @PostMapping("/roles")
    public R<Map<String, Object>> createRole(@Valid @RequestBody RoleReq req) {
        LoginUser me = requireLogin();
        SysRole r = userService.createRole(req.getCode(), req.getName(),
                req.getDescription(), req.getPermissions());
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_USER, r.getCode(),
                "新增角色 " + r.getName() + "（" + r.getCode() + "）",
                "操作人 " + me.username());
        return R.ok(Map.of("id", r.getId(), "code", r.getCode()));
    }

    @PutMapping("/roles/{id}")
    public R<Map<String, Object>> updateRole(@PathVariable Long id, @RequestBody RoleReq req) {
        LoginUser me = requireLogin();
        SysRole r = userService.updateRole(id, req.getName(), req.getDescription(), req.getPermissions());
        audit.ok(AuditLog.ACTION_UPDATE, AuditLog.TARGET_USER, r.getCode(),
                "修改角色 " + r.getName() + " 的权限，共 " +
                        (req.getPermissions() == null ? "未变更" : req.getPermissions().size() + " 项"),
                "操作人 " + me.username());
        return R.ok(Map.of("id", r.getId(), "code", r.getCode()));
    }

    @DeleteMapping("/roles/{id}")
    public R<Void> deleteRole(@PathVariable Long id) {
        LoginUser me = requireLogin();
        userService.deleteRole(id);
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_USER, String.valueOf(id),
                "删除角色 id=" + id, "操作人 " + me.username());
        return R.ok();
    }

    @GetMapping("/permissions")
    public R<List<Map<String, Object>>> permissions() {
        return R.ok(userService.permissions());
    }

    // ---------------------------------------------------------------- 内部

    private LoginUser requireLogin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof LoginUser me)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return me;
    }

    @Data
    public static class CreateReq {
        @NotBlank(message = "登录名不能为空")
        private String username;
        @NotBlank(message = "密码不能为空")
        private String password;
        private String displayName;
        private String phone;
        private String remark;
        @NotEmpty(message = "至少要选一个角色")
        private List<String> roleCodes;
        /**
         * 这个账号的 AI 总管叫什么。
         *
         * <p>可以留空 —— 留空时按顺序表挑一个没被占用的名字（小北、小满……），
         * 用户登录后可以在「AI 身份」页自己改。之所以允许管理员在建号时就指定，
         * 是因为"张三的助手叫小北、李四的助手叫小满"这种对应关系，
         * 由建号的人一次定下来，比让每个人自己去猜要顺手。
         */
        private String aiName;
    }

    @Data
    public static class UpdateReq {
        private String displayName;
        private String phone;
        private String remark;
        private List<String> roleCodes;
    }

    @Data
    public static class StatusReq {
        private Boolean active;
    }

    @Data
    public static class TeamLeadReq {
        private Boolean teamLead;
    }

    @Data
    public static class ChangePwdReq {
        @NotBlank(message = "原密码不能为空")
        private String oldPassword;
        @NotBlank(message = "新密码不能为空")
        private String newPassword;
    }

    @Data
    public static class RoleReq {
        private String code;
        private String name;
        private String description;
        private List<String> permissions;
    }
}
