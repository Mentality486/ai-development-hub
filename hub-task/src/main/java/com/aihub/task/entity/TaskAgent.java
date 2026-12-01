package com.aihub.task.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 任务与 Agent 的关系。对应表 hub_task_agent。 */
@Data
@TableName("hub_task_agent")
public class TaskAgent {

    public static final String ROLE_PRIMARY = "PRIMARY";
    public static final String ROLE_REVIEWER = "REVIEWER";
    public static final String ROLE_ASSIST = "ASSIST";

    public static final String STATUS_ASSIGNED = "ASSIGNED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;
    private Long agentId;

    /** PRIMARY/REVIEWER/ASSIST */
    private String role;

    /** 匹配得分，用于事后复盘"当初为什么选它" */
    private Integer score;
    /** 打分明细，可解释（能力分×权重 + 成功率 + 负载…） */
    private String scoreDetail;

    private Long sessionId;

    /** ASSIGNED/RUNNING/DONE/FAILED */
    private String status;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
