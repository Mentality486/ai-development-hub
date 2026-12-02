package com.aihub.project.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 项目级键值配置。对应表 hub_project_config。
 *
 * <p>用键值表而不是给主表加列：项目级配置是开放集合（是否允许本地提交、
 * 构建并行度、是否跳过集成测试……），加一项不该动表结构。
 *
 * <p>{@code valueType} 存在的意义：库里统一存字符串，读取时要知道怎么转。
 * 没有它就只能靠 key 名猜，改一次语义就出错。
 */
@Data
@TableName("hub_project_config")
public class ProjectConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;

    /** 如 allow_local_commit。 */
    private String configKey;

    private String configValue;

    /** BOOLEAN / INT / STRING / PATH */
    private String valueType;

    /** 直接显示在页面上，让人知道这一项是干什么的。 */
    private String description;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String TYPE_BOOLEAN = "BOOLEAN";
    public static final String TYPE_INT = "INT";
    public static final String TYPE_STRING = "STRING";
    public static final String TYPE_PATH = "PATH";

    public boolean asBoolean() {
        return "true".equalsIgnoreCase(configValue == null ? "" : configValue.trim())
                || "1".equals(configValue == null ? "" : configValue.trim());
    }

    public Integer asInt(Integer fallback) {
        try {
            return configValue == null || configValue.isBlank() ? fallback : Integer.valueOf(configValue.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
