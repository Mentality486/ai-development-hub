package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 可切换的大模型清单。对应表 hub_model_option。
 *
 * <p>为什么放库里而不是写死在代码：DeepSeek 增减模型时改一行配置就行，不用发版。
 * 而且前端下拉框直接读它，不会出现"代码里有、页面没有"的错位。
 *
 * <p>{@code modelId} 必须是<b>真实 API 模型 ID</b>。{@code deepseek-v4.1-flash} 是产品名，
 * 传给 API 会被拒并报 {@code The supported API model names are deepseek-flash, deepseek-v4-pro}。
 */
@Data
@TableName("hub_model_option")
public class ModelOption {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 供应商标识，目前只有 deepseek */
    private String provider;

    /** 真实 API 模型 ID */
    private String modelId;

    /** 给人看的名字 */
    private String displayName;

    /** 能力/限制说明，直接显示在下拉框后面 */
    private String note;

    private Boolean enabled;

    private Integer sortNo;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
