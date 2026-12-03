package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("sys_user")
public class SysUser {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String username;
    private String passwordHash;
    private String displayName;
    private String wechatId;
    private String phone;
    private String status;

    /**
     * 是否团队长。
     *
     * <p><b>为什么是账号上的一个标记，而不是一个新角色</b>：角色回答"能做什么"
     * （看配置、改项目），团队长回答"能看见谁"。混在一起的话，想让一个人
     * 看到团队名单，就得把 manage 权限一并给出去 —— 看得见和改得动是两件事。
     *
     * <p>ADMIN 角色也不等于团队长：将来完全可以有一个能管配置、但不带团队的
     * 管理员。这两件事分开存，页面和鉴权才能各按各的口径判断。
     *
     * <p>存量账号里只有 admin 在 V23 迁移里被标为团队长，其余默认 0。
     */
    private Boolean teamLead;

    /** 下次登录必须改密。管理员重置密码后置 1。 */
    private Boolean mustChangePassword;

    private String remark;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";
}
