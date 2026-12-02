package com.aihub.system.user;

import com.aihub.common.BusinessException;
import com.aihub.system.entity.SysRole;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysPermissionMapper;
import com.aihub.system.mapper.SysRoleMapper;
import com.aihub.system.mapper.SysUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户与角色管理的护栏测试。
 *
 * <p>重点不在 CRUD 能不能跑通，而在<b>防呆规则</b>：
 * 这些规则失效的后果是"系统没人能管了"，而且发生时通常没人立刻发现。
 */
class UserServiceGuardTest {

    private SysUserMapper userMapper;
    private SysRoleMapper roleMapper;
    private SysPermissionMapper permissionMapper;
    private UserService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(SysUserMapper.class);
        roleMapper = mock(SysRoleMapper.class);
        permissionMapper = mock(SysPermissionMapper.class);
        service = new UserService(userMapper, roleMapper, permissionMapper);
    }

    private SysRole role(String code) {
        SysRole r = new SysRole();
        r.setId((long) code.hashCode());
        r.setCode(code);
        r.setName(code);
        r.setBuiltin(true);
        return r;
    }

    private SysUser user(Long id, String name, String status) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername(name);
        u.setDisplayName(name);
        u.setStatus(status);
        u.setPasswordHash(new BCryptPasswordEncoder().encode("orig123456"));
        return u;
    }

    // ------------------------------------------------------------ 防呆：不能把自己锁死

    @Test
    @DisplayName("不能删除自己")
    void cannotDeleteSelf() {
        when(userMapper.selectById(7L)).thenReturn(user(7L, "admin", SysUser.STATUS_ACTIVE));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.delete(7L, 7L));
        assertTrue(e.getMessage().contains("不能删除自己"), e.getMessage());
        verify(userMapper, never()).deleteById(anyLong());
    }

    @Test
    @DisplayName("不能停用自己")
    void cannotDisableSelf() {
        when(userMapper.selectById(7L)).thenReturn(user(7L, "admin", SysUser.STATUS_ACTIVE));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.setStatus(7L, false, 7L));
        assertTrue(e.getMessage().contains("不能停用自己"), e.getMessage());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    @DisplayName("不能停用最后一个启用的管理员")
    void cannotDisableLastActiveAdmin() {
        when(userMapper.selectById(7L)).thenReturn(user(7L, "admin", SysUser.STATUS_ACTIVE));
        when(roleMapper.selectCodesByUserId(7L)).thenReturn(List.of(SysRole.ADMIN));
        when(roleMapper.countActiveUsersByRoleCode(SysRole.ADMIN)).thenReturn(1);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.setStatus(7L, false, 99L));
        assertTrue(e.getMessage().contains("最后一个启用的管理员"), e.getMessage());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    @DisplayName("还有别的管理员时，可以停用这一个")
    void canDisableWhenAnotherAdminRemains() {
        SysUser u = user(7L, "admin", SysUser.STATUS_ACTIVE);
        when(userMapper.selectById(7L)).thenReturn(u);
        when(roleMapper.selectCodesByUserId(7L)).thenReturn(List.of(SysRole.ADMIN));
        when(roleMapper.countActiveUsersByRoleCode(SysRole.ADMIN)).thenReturn(2);

        service.setStatus(7L, false, 99L);

        assertEquals(SysUser.STATUS_DISABLED, u.getStatus());
        verify(userMapper).updateById(u);
    }

    @Test
    @DisplayName("不能把最后一个管理员降级成普通角色")
    void cannotDemoteLastAdmin() {
        when(userMapper.selectById(7L)).thenReturn(user(7L, "admin", SysUser.STATUS_ACTIVE));
        when(roleMapper.selectCodesByUserId(7L)).thenReturn(List.of(SysRole.ADMIN));
        when(roleMapper.countActiveUsersByRoleCode(SysRole.ADMIN)).thenReturn(1);
        when(roleMapper.selectByCode("VIEWER")).thenReturn(role("VIEWER"));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(7L, "admin", null, null, List.of("VIEWER")));
        assertTrue(e.getMessage().contains("最后一个启用的管理员"), e.getMessage());
        verify(roleMapper, never()).deleteUserRoles(anyLong());
    }

    // ------------------------------------------------------------ 角色

    @Test
    @DisplayName("内置角色不能删除")
    void cannotDeleteBuiltinRole() {
        SysRole r = role("ADMIN");
        when(roleMapper.selectById(1L)).thenReturn(r);
        r.setId(1L);

        BusinessException e = assertThrows(BusinessException.class, () -> service.deleteRole(1L));
        assertTrue(e.getMessage().contains("内置角色"), e.getMessage());
        verify(roleMapper, never()).deleteById(anyLong());
    }

    @Test
    @DisplayName("还有人挂着的角色不能删除，且要说清有几个人")
    void cannotDeleteRoleInUse() {
        SysRole r = role("OPS");
        r.setId(2L);
        r.setBuiltin(false);
        when(roleMapper.selectById(2L)).thenReturn(r);
        when(roleMapper.countUsersByRole(2L)).thenReturn(3);

        BusinessException e = assertThrows(BusinessException.class, () -> service.deleteRole(2L));
        assertTrue(e.getMessage().contains("3 个用户"), e.getMessage());
    }

    @Test
    @DisplayName("新增角色码统一转大写，避免 ADMIN 与 admin 各挂一套权限")
    void roleCodeIsUpperCased() {
        when(roleMapper.selectByCode("OPS")).thenReturn(null);
        when(permissionMapper.selectIdByCode(anyString())).thenReturn(null);

        SysRole created = service.createRole("ops", "运维", null, List.of());

        assertEquals("OPS", created.getCode());
    }

    @Test
    @DisplayName("权限码里混进库里没登记的，忽略掉而不是整个失败")
    void unknownPermissionCodesAreIgnored() {
        when(roleMapper.selectByCode("OPS")).thenReturn(null);
        when(permissionMapper.selectIdByCode("task:view")).thenReturn(11L);
        when(permissionMapper.selectIdByCode("nope:nope")).thenReturn(null);

        SysRole created = service.createRole("OPS", "运维", null, List.of("task:view", "nope:nope"));

        verify(permissionMapper).insertRolePermission(created.getId(), 11L);
        verify(permissionMapper, never()).insertRolePermission(anyLong(), org.mockito.ArgumentMatchers.eq(0L));
    }

    // ------------------------------------------------------------ 密码

    @Test
    @DisplayName("密码太短要拒")
    void rejectsShortPassword() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create("bob", "123", null, null, null, List.of("VIEWER")));
        assertTrue(e.getMessage().contains("至少"), e.getMessage());
        verify(userMapper, never()).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("纯数字密码要拒 —— 最容易撞库的形态")
    void rejectsAllDigitsPassword() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create("bob", "12345678", null, null, null, List.of("VIEWER")));
        assertTrue(e.getMessage().contains("不能全是数字"), e.getMessage());
    }

    @Test
    @DisplayName("登录名被已停用账号占着也不许重复")
    void rejectsDuplicateUsernameEvenIfDisabled() {
        when(userMapper.selectAnyByUsername("bob")).thenReturn(user(9L, "bob", SysUser.STATUS_DISABLED));

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.create("bob", "abc12345", null, null, null, List.of("VIEWER")));
        assertTrue(e.getMessage().contains("已被占用"), e.getMessage());
    }

    @Test
    @DisplayName("新建的用户必须首次改密")
    void newUserMustChangePassword() {
        when(userMapper.selectAnyByUsername("bob")).thenReturn(null);
        when(roleMapper.selectByCode("VIEWER")).thenReturn(role("VIEWER"));

        SysUser u = service.create("bob", "abc12345", null, null, null, List.of("VIEWER"));

        assertTrue(Boolean.TRUE.equals(u.getMustChangePassword()));
        verify(userMapper).insert(u);
        verify(roleMapper).insertUserRole(u.getId(), role("VIEWER").getId());
    }

    @Test
    @DisplayName("改密码必须验旧密码")
    void changePasswordRequiresOldPassword() {
        SysUser u = user(7L, "bob", SysUser.STATUS_ACTIVE);
        when(userMapper.selectById(7L)).thenReturn(u);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.changePassword(7L, "wrongold!", "newpass123"));
        assertTrue(e.getMessage().contains("原密码"), e.getMessage());
        verify(userMapper, never()).updateById(any(SysUser.class));
    }

    @Test
    @DisplayName("新密码不能与旧密码相同")
    void rejectsSamePassword() {
        SysUser u = user(7L, "bob", SysUser.STATUS_ACTIVE);
        when(userMapper.selectById(7L)).thenReturn(u);

        BusinessException e = assertThrows(BusinessException.class,
                () -> service.changePassword(7L, "orig123456", "orig123456"));
        assertTrue(e.getMessage().contains("不能与原密码相同"), e.getMessage());
    }

    @Test
    @DisplayName("改密码成功后清掉强制改密标记")
    void clearsMustChangePassword() {
        SysUser u = user(7L, "bob", SysUser.STATUS_ACTIVE);
        u.setMustChangePassword(true);
        when(userMapper.selectById(7L)).thenReturn(u);

        service.changePassword(7L, "orig123456", "brandnew789");

        assertFalse(Boolean.TRUE.equals(u.getMustChangePassword()));
        assertTrue(new BCryptPasswordEncoder().matches("brandnew789", u.getPasswordHash()));
    }

    @Test
    @DisplayName("重置出来的临时密码每次都不一样，且不含易混字符")
    void resetPasswordProducesDistinctReadablePassword() {
        SysUser u = user(7L, "bob", SysUser.STATUS_ACTIVE);
        when(userMapper.selectById(7L)).thenReturn(u);

        String a = service.resetPassword(7L);
        String b = service.resetPassword(7L);

        assertNotEquals(a, b);
        assertEquals(12, a.length());
        assertFalse(a.contains("0"), "临时密码不该含 0（与 O 混淆）");
        assertFalse(a.contains("l"), "临时密码不该含 l（与 1 混淆）");
        assertTrue(Boolean.TRUE.equals(u.getMustChangePassword()), "重置后必须强制改密");
    }

    // ------------------------------------------------------------ 权限

    @Test
    @DisplayName("ADMIN 无视权限清单，永远放行")
    void adminBypassesPermissionList() {
        when(roleMapper.selectCodesByUserId(1L)).thenReturn(List.of(SysRole.ADMIN));
        when(permissionMapper.selectCodesByUserId(1L)).thenReturn(List.of());

        assertTrue(service.hasPermission(1L, "user:manage"));
    }

    @Test
    @DisplayName("普通角色只认自己清单里的权限")
    void normalRoleOnlyHasListedPermissions() {
        when(roleMapper.selectCodesByUserId(2L)).thenReturn(List.of("VIEWER"));
        when(permissionMapper.selectCodesByUserId(2L)).thenReturn(List.of("task:view"));

        assertTrue(service.hasPermission(2L, "task:view"));
        assertFalse(service.hasPermission(2L, "user:manage"));
    }
}
