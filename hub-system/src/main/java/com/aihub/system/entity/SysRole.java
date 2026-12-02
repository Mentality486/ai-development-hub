package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("sys_role")
public class SysRole {

    /** 内置管理员角色码。改这个常量前先想清楚：代码里有几处按它判断。 */
    public static final String ADMIN = "ADMIN";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String code;
    private String name;
    private String description;

    /** 1 = 内置角色，不允许删除。删掉 ADMIN 就等于把自己锁在门外。 */
    @TableField("builtin")
    private Boolean builtin;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
