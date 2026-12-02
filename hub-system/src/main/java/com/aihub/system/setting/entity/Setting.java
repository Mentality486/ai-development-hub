package com.aihub.system.setting.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 系统设置。
 *
 * <p>统一按字符串存值，靠 {@link #valType} 决定怎么解析。理由：
 * 一个键一张表的时代过去了，但把 int / boolean / decimal 分成三列存更糟 ——
 * 取值时要先判断哪一列非空，还容易三列都填。字符串 + 类型标记只有一处真相。
 */
@Data
@TableName("hub_setting")
public class Setting {

    public static final String TYPE_INT = "INT";
    public static final String TYPE_DECIMAL = "DECIMAL";
    public static final String TYPE_BOOLEAN = "BOOLEAN";
    public static final String TYPE_STRING = "STRING";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String settingKey;

    private String settingVal;

    private String valType;

    private String groupName;

    private String label;

    private String hint;

    private BigDecimal minVal;

    private BigDecimal maxVal;

    /** 1=内置项，不许删，只能改值 */
    private Integer builtin;

    private String updatedBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
