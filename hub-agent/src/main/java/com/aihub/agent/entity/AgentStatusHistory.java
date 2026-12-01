package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** Agent 状态变更历史。对应表 agent_status_history。用于回答"为什么现在不可用"。 */
@Data
@TableName("agent_status_history")
public class AgentStatusHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long agentId;
    private String fromStatus;
    private String toStatus;
    private String reason;
    private String detail;
    private LocalDateTime createdAt;
}
