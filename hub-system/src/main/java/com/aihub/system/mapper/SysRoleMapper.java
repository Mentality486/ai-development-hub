package com.aihub.system.mapper;

import com.aihub.system.entity.SysRole;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface SysRoleMapper extends BaseMapper<SysRole> {

    @Select("SELECT * FROM sys_role ORDER BY id")
    List<SysRole> selectAllOrdered();

    @Select("SELECT * FROM sys_role WHERE code = #{code}")
    SysRole selectByCode(@Param("code") String code);

    /** 某用户拥有的角色。 */
    @Select("""
            SELECT r.* FROM sys_role r
            JOIN sys_user_role ur ON ur.role_id = r.id
            WHERE ur.user_id = #{userId}
            ORDER BY r.id
            """)
    List<SysRole> selectByUserId(@Param("userId") Long userId);

    /** 某用户拥有的角色码。鉴权只认这些字符串。 */
    @Select("""
            SELECT r.code FROM sys_role r
            JOIN sys_user_role ur ON ur.role_id = r.id
            WHERE ur.user_id = #{userId}
            """)
    List<String> selectCodesByUserId(@Param("userId") Long userId);

    @Delete("DELETE FROM sys_user_role WHERE user_id = #{userId}")
    int deleteUserRoles(@Param("userId") Long userId);

    @Insert("INSERT INTO sys_user_role (user_id, role_id) VALUES (#{userId}, #{roleId})"
            + " ON DUPLICATE KEY UPDATE user_id = user_id")
    int insertUserRole(@Param("userId") Long userId, @Param("roleId") Long roleId);

    /** 有多少用户还挂着这个角色。删角色前要问一句。 */
    @Select("SELECT COUNT(*) FROM sys_user_role WHERE role_id = #{roleId}")
    int countUsersByRole(@Param("roleId") Long roleId);

    @Select("""
            SELECT COUNT(*) FROM sys_user u
            JOIN sys_user_role ur ON ur.user_id = u.id
            JOIN sys_role r ON r.id = ur.role_id
            WHERE r.code = #{roleCode} AND u.status = 'ACTIVE'
            """)
    int countActiveUsersByRoleCode(@Param("roleCode") String roleCode);
}
