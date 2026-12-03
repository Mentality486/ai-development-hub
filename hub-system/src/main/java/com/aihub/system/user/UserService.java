package com.aihub.system.user;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.entity.SysRole;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysPermissionMapper;
import com.aihub.system.mapper.SysRoleMapper;
import com.aihub.system.mapper.SysUserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户与角色管理。
 *
 * <p>几条硬规则，都写在代码里而不是页面上：
 * <ul>
 *   <li>不能删自己 —— 管理员点一下"删除"把自己删了，就没人能把他加回来。</li>
 *   <li>不能停用自己 —— 同上。</li>
 *   <li>不能停用/删除最后一个可登录的管理员 —— 系统会变成没人能管的状态，
 *       而且这事没法通过微信补救（微信也走这套鉴权）。</li>
 *   <li>内置角色（ADMIN/OPERATOR/VIEWER）不能删，但可以改它的权限分配。</li>
 * </ul>
 */
@Slf4j
@Service
public class UserService {

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    /** 密码最短长度。6 位是底线，再短就是摆设。 */
    private static final int MIN_PASSWORD = 6;

    /** BCrypt 的输入上限是 72 字节，超了会被静默截断 —— 不如直接拒掉。 */
    private static final int MAX_PASSWORD = 72;

    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final SysPermissionMapper permissionMapper;

    public UserService(SysUserMapper userMapper, SysRoleMapper roleMapper,
                       SysPermissionMapper permissionMapper) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.permissionMapper = permissionMapper;
    }

    // ---------------------------------------------------------------- 查询

    /** 用户列表，带角色码与角色名。密码哈希不出这个类。 */
    public List<Map<String, Object>> list() {
        return list(null);
    }

    /**
     * 按可见范围取用户列表。
     *
     * <p><b>口径</b>：团队长看全部；普通成员只看到自己。
     *
     * <p><b>为什么不给普通成员看全量</b>：这张表里有手机号、备注、角色、
     * 最后登录时间 —— 一份完整的通讯录加权限清单。需求原话是
     * 「admin 能看到当前环境的所有成员」，反过来说就是别人不该看到。
     *
     * <p><b>为什么不是"只能看自己"这种更严的做法</b>：成员要在
     * 「绑定微信」「项目负责人」这类下拉里选到同事，一个也选不到会让人
     * 以为系统坏了。所以列表按团队长 / 非团队长两档，而不是按"自己"硬切。
     *
     * @param viewerId 当前登录者；null（内部调用）按全量处理
     */
    public List<Map<String, Object>> list(Long viewerId) {
        List<SysUser> users;
        if (viewerId != null && !isTeamLead(viewerId)) {
            SysUser self = userMapper.selectById(viewerId);
            users = self == null ? List.of() : List.of(self);
        } else {
            users = userMapper.selectAllOrdered();
        }
        List<Map<String, Object>> out = new ArrayList<>(users.size());
        for (SysUser u : users) {
            out.add(toView(u));
        }
        return out;
    }

    /**
     * 选人下拉用的精简列表：所有启用账号，不做可见范围裁剪。
     *
     * <p>与 {@link #list(Long)} 的区别是<b>用途不同</b>：那个回答"我能管谁"
     * （所以团队长才看全部），这个回答"系统里有哪些人"
     * （所以任何登录用户都能拿到姓名）。
     *
     * <p>返回裸实体是有意的：调用方只会取 id / username / displayName / teamLead，
     * 页面层拿不到手机号和角色。别把这里换成 {@code toView}，那会顺手把
     * 手机号、备注、最后登录时间一起带出去。
     */
    public List<SysUser> listForPicker() {
        return userMapper.selectAllOrdered();
    }

    /**
     * 这个人是不是团队长。
     *
     * <p>查不到一律按"不是"处理 —— 判定失败时给出更小的可见范围，
     * 而不是更大的。
     */
    public boolean isTeamLead(Long userId) {
        if (userId == null) {
            return false;
        }
        SysUser u = userMapper.selectById(userId);
        return u != null && Boolean.TRUE.equals(u.getTeamLead());
    }

    /** 设为 / 取消团队长。 */
    @Transactional
    public SysUser setTeamLead(Long id, boolean teamLead, Long operatorId) {
        SysUser u = requireUser(id);
        if (!teamLead && !isTeamLead(id)) {
            return u;
        }
        if (!teamLead && id.equals(operatorId)) {
            // 自己把自己从团队长降下来，页面上会立刻看不到成员列表 ——
            // 而且如果他是最后一个团队长，就没人能再把团队打开
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不能取消自己的团队长身份 —— 取消后会立刻看不到成员列表，也改不回来");
        }
        u.setTeamLead(teamLead);
        userMapper.updateById(u);
        log.info("用户 {}（id={}）团队长标记改为 {}", u.getUsername(), id, teamLead);
        return u;
    }

    /** 单个用户详情。 */
    public Map<String, Object> detail(Long id) {
        SysUser u = requireUser(id);
        return toView(u);
    }

    /** 角色列表，带每个角色的用户数与权限码。 */
    public List<Map<String, Object>> roles() {
        List<SysRole> roles = roleMapper.selectAllOrdered();
        List<Map<String, Object>> out = new ArrayList<>(roles.size());
        for (SysRole r : roles) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", r.getId());
            m.put("code", r.getCode());
            m.put("name", r.getName());
            m.put("description", r.getDescription());
            m.put("builtin", Boolean.TRUE.equals(r.getBuiltin()));
            m.put("userCount", roleMapper.countUsersByRole(r.getId()));
            m.put("permissions", permissionMapper.selectCodesByRoleId(r.getId()));
            out.add(m);
        }
        return out;
    }

    /** 全部权限点，按 type 与 sort 排好，前端直接分组渲染。 */
    public List<Map<String, Object>> permissions() {
        return permissionMapper.selectAllOrdered().stream().map(p -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", p.getId());
            m.put("code", p.getCode());
            m.put("name", p.getName());
            m.put("type", p.getType());
            m.put("sort", p.getSort());
            return m;
        }).toList();
    }

    /** 某用户实际拥有的权限码（多角色累计去重）。前端据此显示菜单。 */
    public List<String> permissionsOf(Long userId) {
        return permissionMapper.selectCodesByUserId(userId);
    }

    /** 某用户是否拥有某权限。ADMIN 无视清单直接放行。 */
    public boolean hasPermission(Long userId, String code) {
        List<String> roleCodes = roleMapper.selectCodesByUserId(userId);
        if (roleCodes.contains(SysRole.ADMIN)) {
            return true;
        }
        return permissionMapper.selectCodesByUserId(userId).contains(code);
    }

    /**
     * 这个人是不是还在用管理员给的初始密码。
     *
     * <p>前端据此弹「必须先改密码」的框。查不到用户时按 false 处理 ——
     * 这个字段只影响要不要弹框，不该因为它让人登不进来。
     */
    public boolean mustChangePassword(Long userId) {
        SysUser u = userMapper.selectById(userId);
        return u != null && Boolean.TRUE.equals(u.getMustChangePassword());
    }

    // ---------------------------------------------------------------- 用户增删改

    /**
     * 新增用户。
     *
     * @param username    登录名，唯一
     * @param rawPassword 明文密码，只在这里出现一次，随后只留 BCrypt 哈希
     * @param roleCodes   角色码列表，至少一个
     */
    @Transactional
    public SysUser create(String username, String rawPassword, String displayName,
                          String phone, String remark, List<String> roleCodes) {
        String name = requireText(username, "登录名");
        validatePassword(rawPassword);

        // 先查重名再解析角色：角色是从下拉框选的，几乎不会错；
        // 而重名是用户手打的名字，最可能是真正的问题。先报最能指导操作的那条。
        if (userMapper.selectAnyByUsername(name) != null) {
            // 已停用的账号也算占用：同名两条记录之后，"这个用户名是谁的"就说不清了
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "登录名「" + name + "」已被占用（可能是已停用的账号）");
        }
        List<SysRole> roles = resolveRoles(roleCodes);

        SysUser u = new SysUser();
        u.setUsername(name);
        u.setPasswordHash(ENCODER.encode(rawPassword));
        u.setDisplayName(blankTo(displayName, name));
        u.setPhone(trimToNull(phone));
        u.setRemark(trimToNull(remark));
        u.setStatus(SysUser.STATUS_ACTIVE);
        // 新建的账号一律要求首次登录改密：管理员知道初始密码这件事本身就该被消除
        u.setMustChangePassword(true);
        userMapper.insert(u);

        bindRoles(u.getId(), roles);
        log.info("新增用户 {}（id={}），角色 {}", name, u.getId(), codesOf(roles));
        return u;
    }

    /**
     * 修改用户资料与角色。密码不在这里改 —— 换密码和"改备注"是两件性质不同的事，
     * 混在一个表单里容易手滑把别人的密码覆盖掉。
     */
    @Transactional
    public SysUser update(Long id, String displayName, String phone, String remark,
                          List<String> roleCodes) {
        SysUser u = requireUser(id);
        u.setDisplayName(blankTo(displayName, u.getUsername()));
        u.setPhone(trimToNull(phone));
        u.setRemark(trimToNull(remark));

        if (roleCodes != null) {
            List<SysRole> roles = resolveRoles(roleCodes);
            guardLastAdmin(u, roles);
            userMapper.updateById(u);
            roleMapper.deleteUserRoles(id);
            bindRoles(id, roles);
            log.info("用户 {}（id={}）角色改为 {}", u.getUsername(), id, codesOf(roles));
        } else {
            // updateById 跳过 null 字段，所以 phone/remark 清空要单独处理
            userMapper.updateById(u);
            userMapper.clearOptionalFields(id, u.getPhone(), u.getRemark());
        }
        return u;
    }

    /** 启用 / 停用。停用自己或最后一个管理员会被拒。 */
    @Transactional
    public SysUser setStatus(Long id, boolean active, Long operatorId) {
        SysUser u = requireUser(id);
        if (!active) {
            if (id.equals(operatorId)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "不能停用自己的账号 —— 停用后就没人能把你改回来了");
            }
            guardLastActiveAdmin(u);
        }
        u.setStatus(active ? SysUser.STATUS_ACTIVE : SysUser.STATUS_DISABLED);
        userMapper.updateById(u);
        log.info("用户 {}（id={}）状态改为 {}", u.getUsername(), id, u.getStatus());
        return u;
    }

    /** 删除。删自己、删最后一个管理员都会被拒。关联表一并清掉。 */
    @Transactional
    public void delete(Long id, Long operatorId) {
        SysUser u = requireUser(id);
        if (id.equals(operatorId)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不能删除自己的账号");
        }
        guardLastActiveAdmin(u);
        roleMapper.deleteUserRoles(id);
        userMapper.deleteById(id);
        log.info("删除用户 {}（id={}）", u.getUsername(), id);
    }

    /**
     * 重置密码。不留旧密码，也不让管理员自定义 —— 管理员知道别人密码这件事本身就是风险。
     *
     * @return 新的临时密码，只返回这一次
     */
    @Transactional
    public String resetPassword(Long id) {
        SysUser u = requireUser(id);
        String temp = randomPassword();
        u.setPasswordHash(ENCODER.encode(temp));
        u.setMustChangePassword(true);
        userMapper.updateById(u);
        log.info("已重置用户 {}（id={}）的密码", u.getUsername(), id);
        return temp;
    }

    /** 用户自己改密码。必须验旧密码 —— 否则拿到令牌的人可以直接换掉密码锁死账号。 */
    @Transactional
    public void changePassword(Long id, String oldPassword, String newPassword) {
        SysUser u = requireUser(id);
        if (!ENCODER.matches(oldPassword, u.getPasswordHash())) {
            throw new BusinessException(ErrorCode.BAD_CREDENTIALS, "原密码不正确");
        }
        validatePassword(newPassword);
        if (ENCODER.matches(newPassword, u.getPasswordHash())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "新密码不能与原密码相同");
        }
        u.setPasswordHash(ENCODER.encode(newPassword));
        u.setMustChangePassword(false);
        userMapper.updateById(u);
        log.info("用户 {}（id={}）已修改自己的密码", u.getUsername(), id);
    }

    // ---------------------------------------------------------------- 角色增删改

    /** 新增角色。code 大写去空格，避免出现 admin 与 ADMIN 两个角色各有一套权限。 */
    @Transactional
    public SysRole createRole(String code, String name, String description, List<String> permissionCodes) {
        String c = requireText(code, "角色码").toUpperCase();
        if (roleMapper.selectByCode(c) != null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "角色码「" + c + "」已存在");
        }
        SysRole r = new SysRole();
        r.setCode(c);
        r.setName(requireText(name, "角色名"));
        r.setDescription(trimToNull(description));
        r.setBuiltin(false);
        roleMapper.insert(r);
        bindPermissions(r.getId(), permissionCodes);
        log.info("新增角色 {}（id={}）", c, r.getId());
        return r;
    }

    @Transactional
    public SysRole updateRole(Long id, String name, String description, List<String> permissionCodes) {
        SysRole r = requireRole(id);
        r.setName(requireText(name, "角色名"));
        r.setDescription(trimToNull(description));
        roleMapper.updateById(r);
        if (permissionCodes != null) {
            bindPermissions(id, permissionCodes);
        }
        log.info("更新角色 {}（id={}）", r.getCode(), id);
        return r;
    }

    /** 删角色。内置角色与"还有人挂着"的角色都不许删。 */
    @Transactional
    public void deleteRole(Long id) {
        SysRole r = requireRole(id);
        if (Boolean.TRUE.equals(r.getBuiltin())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "「" + r.getName() + "」是内置角色，不能删除");
        }
        int users = roleMapper.countUsersByRole(id);
        if (users > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "还有 " + users + " 个用户属于「" + r.getName() + "」，先把他们换到别的角色");
        }
        permissionMapper.deleteByRoleId(id);
        roleMapper.deleteById(id);
        log.info("删除角色 {}（id={}）", r.getCode(), id);
    }

    // ---------------------------------------------------------------- 内部

    private Map<String, Object> toView(SysUser u) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("phone", u.getPhone());
        m.put("remark", u.getRemark());
        m.put("status", u.getStatus());
        // 用 Boolean.TRUE.equals 而不是直接放字段值：存量行在 V23 之前是 null，
        // 直接放会让前端拿到 undefined，el-tag 的 v-if 判不出来
        m.put("teamLead", Boolean.TRUE.equals(u.getTeamLead()));
        m.put("mustChangePassword", Boolean.TRUE.equals(u.getMustChangePassword()));
        m.put("lastLoginAt", u.getLastLoginAt());
        m.put("createdAt", u.getCreatedAt());
        List<SysRole> roles = roleMapper.selectByUserId(u.getId());
        m.put("roleCodes", roles.stream().map(SysRole::getCode).toList());
        m.put("roleNames", roles.stream().map(SysRole::getName).toList());
        return m;
    }

    private void bindRoles(Long userId, List<SysRole> roles) {
        for (SysRole r : roles) {
            roleMapper.insertUserRole(userId, r.getId());
        }
    }

    private void bindPermissions(Long roleId, List<String> codes) {
        permissionMapper.deleteByRoleId(roleId);
        if (codes == null || codes.isEmpty()) {
            return;
        }
        Set<String> valid = new HashSet<>();
        for (String code : codes) {
            Long pid = permissionMapper.selectIdByCode(code);
            if (pid == null) {
                // 传了库里没有的权限码：忽略而不是报错，允许前端清单比库里旧
                log.warn("忽略未知权限码：{}", code);
                continue;
            }
            if (valid.add(code)) {
                permissionMapper.insertRolePermission(roleId, pid);
            }
        }
    }

    private List<SysRole> resolveRoles(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "至少要选一个角色");
        }
        List<SysRole> out = new ArrayList<>(codes.size());
        for (String c : codes) {
            SysRole r = roleMapper.selectByCode(c);
            if (r == null) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "角色「" + c + "」不存在");
            }
            out.add(r);
        }
        return out;
    }

    /** 改角色时检查：如果这会把最后一个管理员降级，就不许改。 */
    private void guardLastAdmin(SysUser u, List<SysRole> nextRoles) {
        boolean wasAdmin = roleMapper.selectCodesByUserId(u.getId()).contains(SysRole.ADMIN);
        boolean stillAdmin = nextRoles.stream().anyMatch(r -> SysRole.ADMIN.equals(r.getCode()));
        if (wasAdmin && !stillAdmin && !SysUser.STATUS_ACTIVE.equals(u.getStatus())) {
            return; // 本来就是停用账号，摘掉管理员不影响可登录管理员数量
        }
        if (wasAdmin && !stillAdmin && roleMapper.countActiveUsersByRoleCode(SysRole.ADMIN) <= 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这是最后一个启用的管理员，不能去掉它的管理员角色 —— 之后没人能管理系统");
        }
    }

    /** 停用/删除前的检查：不能把最后一个可登录管理员弄没了。 */
    private void guardLastActiveAdmin(SysUser u) {
        boolean isAdmin = roleMapper.selectCodesByUserId(u.getId()).contains(SysRole.ADMIN);
        if (!isAdmin || !SysUser.STATUS_ACTIVE.equals(u.getStatus())) {
            return;
        }
        if (roleMapper.countActiveUsersByRoleCode(SysRole.ADMIN) <= 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这是最后一个启用的管理员。先给别的账号加上管理员角色，再来动它");
        }
    }

    private SysUser requireUser(Long id) {
        SysUser u = userMapper.selectById(id);
        if (u == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        return u;
    }

    private SysRole requireRole(Long id) {
        SysRole r = roleMapper.selectById(id);
        if (r == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "角色不存在");
        }
        return r;
    }

    private void validatePassword(String raw) {
        if (raw == null || raw.length() < MIN_PASSWORD) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "密码至少 " + MIN_PASSWORD + " 位");
        }
        if (raw.length() > MAX_PASSWORD) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "密码太长了，请不要超过 " + MAX_PASSWORD + " 个字符");
        }
        // 纯数字最容易被撞库，明确拒掉
        if (raw.matches("\\d+")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "密码不能全是数字");
        }
    }

    /** 生成临时密码：刻意去掉 0/O、1/l/I 这些看着像的字符，管理员要照着念给别人。 */
    private String randomPassword() {
        final String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        StringBuilder sb = new StringBuilder(12);
        java.util.Random rnd = new java.security.SecureRandom();
        for (int i = 0; i < 12; i++) {
            sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private static String requireText(String v, String what) {
        if (v == null || v.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, what + "不能为空");
        }
        return v.trim();
    }

    private static String trimToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String blankTo(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static String codesOf(List<SysRole> roles) {
        return roles.stream().map(SysRole::getCode).toList().toString();
    }
}
