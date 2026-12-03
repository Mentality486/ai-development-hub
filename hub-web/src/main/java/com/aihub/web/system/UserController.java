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
public class UserController {

    private final UserService userService;
    private final SysRoleMapper roleMapper;
    private final AuditService audit;
    /**
     * 微信白名单。
     *
     * <p>删用户时必须把微信上的绑定解开。{@code hub_channel_user.user_id} 刻意没有外键
     * （见 V19 的注释：微信账号与系统账号是两件事，不该被数据库绑死），
     * 代价是删除用户时得手工清 —— 不清的话那条微信会一直认着一个已经不存在的账号，
     * 发消息进来会落到一个"查不到人"的悬空身份上。
     *
     * <p>为什么在控制器里做而不是 {@code UserService}：{@code hub-system} 不依赖
     * {@code hub-channel}（依赖方向是 channel → system），在服务层调会成环。
     */
    private final com.aihub.channel.mapper.ChannelUserMapper channelUserMapper;

    public UserController(UserService userService, SysRoleMapper roleMapper, AuditService audit,
                          com.aihub.channel.mapper.ChannelUserMapper channelUserMapper) {
        this.userService = userService;
        this.roleMapper = roleMapper;
        this.audit = audit;
        this.channelUserMapper = channelUserMapper;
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
        audit.ok(AuditLog.ACTION_CREATE, AuditLog.TARGET_USER, u.getUsername(),
                "新增用户 " + u.getUsername() + "（" + u.getDisplayName() + "），角色 " + req.getRoleCodes(),
                "操作人 " + me.username());
        return R.ok(Map.of("id", u.getId(), "username", u.getUsername()));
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
        Map<String, Object> view = userService.detail(id);
        Object name = view.get("username");
        userService.delete(id, me.id());
        // 解绑这个人名下的微信。不清的话，删了账号之后那条微信还挂着旧 user_id，
        // 发消息进来会认到一个已经不存在的账号上 —— 表现为"机器人不回话但也不报错"。
        int unbound = channelUserMapper.unbindUser(id);
        audit.ok(AuditLog.ACTION_DELETE, AuditLog.TARGET_USER, String.valueOf(name),
                "删除用户 " + name + (unbound > 0 ? "，同时解绑 " + unbound + " 个微信" : ""),
                "操作人 " + me.username());
        return R.ok();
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
