package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Agent 能力画像。对应表 agent_capability。
 * 注意：weight 是人工设定的初始画像，用于同档位内排序，不代表 Agent 的真实能力；
 * 真实成功率由 agent_registry.success_count / fail_count 统计。
 */
@Data
@TableName("agent_capability")
public class AgentCapability {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long agentId;
    /** JAVA_DEV/SPRING_BOOT/REFACTOR/CODE_READ/BUGFIX/ARCH_ANALYSIS/CODE_REVIEW/TESTING/MULTI_MODEL/AUX_DEV */
    private String capabilityCode;
    private String capabilityName;
    /** 0-100，人工初始权重 */
    private Integer weight;
    private Boolean supported;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
