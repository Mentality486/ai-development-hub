package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("sys_permission")
public class SysPermission {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 形如 task:create。授权判断与前端菜单都按它匹配。 */
    private String code;
    private String name;

    /** MENU / ACTION。目前只用于展示分组，不参与鉴权。 */
    private String type;

    private Long parentId;
    private Integer sort;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
