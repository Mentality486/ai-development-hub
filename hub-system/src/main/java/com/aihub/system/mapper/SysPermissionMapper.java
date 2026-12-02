package com.aihub.system.mapper;

import com.aihub.system.entity.SysPermission;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface SysPermissionMapper extends BaseMapper<SysPermission> {

    @Select("SELECT * FROM sys_permission ORDER BY sort, id")
    List<SysPermission> selectAllOrdered();

    /** 某角色已授权的权限码。 */
    @Select("""
            SELECT p.code FROM sys_permission p
            JOIN sys_role_permission rp ON rp.permission_id = p.id
            WHERE rp.role_id = #{roleId}
            ORDER BY p.sort, p.id
            """)
    List<String> selectCodesByRoleId(@Param("roleId") Long roleId);

    /** 某用户通过所有角色累计到的权限码（去重）。 */
    @Select("""
            SELECT DISTINCT p.code FROM sys_permission p
            JOIN sys_role_permission rp ON rp.permission_id = p.id
            JOIN sys_user_role ur ON ur.role_id = rp.role_id
            WHERE ur.user_id = #{userId}
            """)
    List<String> selectCodesByUserId(@Param("userId") Long userId);

    @Delete("DELETE FROM sys_role_permission WHERE role_id = #{roleId}")
    int deleteByRoleId(@Param("roleId") Long roleId);

    @Insert("INSERT INTO sys_role_permission (role_id, permission_id) VALUES (#{roleId}, #{permissionId})"
            + " ON DUPLICATE KEY UPDATE role_id = role_id")
    int insertRolePermission(@Param("roleId") Long roleId, @Param("permissionId") Long permissionId);

    @Select("SELECT id FROM sys_permission WHERE code = #{code}")
    Long selectIdByCode(@Param("code") String code);
}
