package com.aihub.system.mapper;

import com.aihub.system.entity.SysUser;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {

    @Select("SELECT * FROM sys_user WHERE username = #{username} AND status = 'ACTIVE'")
    SysUser selectActiveByUsername(@Param("username") String username);

    /** 按用户名查，不看状态 —— 新增用户时要能查出"这个名字已被停用账号占了"。 */
    @Select("SELECT * FROM sys_user WHERE username = #{username}")
    SysUser selectAnyByUsername(@Param("username") String username);

    @Select("SELECT * FROM sys_user ORDER BY id")
    List<SysUser> selectAllOrdered();

    @Select("SELECT COUNT(*) FROM sys_user WHERE status = 'ACTIVE'")
    int countActive();

    /**
     * 显式把 phone/remark 写成 null。
     *
     * <p>为什么不能只 updateById：MyBatis-Plus 默认 FieldStrategy.NOT_NULL 会跳过 null 字段，
     * 于是"清空手机号"这个操作在库里什么都没发生，页面刷新后旧值又回来了。
     */
    @Update("UPDATE sys_user SET phone = #{phone}, remark = #{remark}, updated_at = NOW(3) WHERE id = #{id}")
    int clearOptionalFields(@Param("id") Long id, @Param("phone") String phone, @Param("remark") String remark);
}
