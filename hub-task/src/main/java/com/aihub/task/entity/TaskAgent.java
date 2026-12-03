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
    /** 任务被取消时，还挂着的人一律记这个，而不是 FAILED —— 取消不是失败。 */
    public static final String STATUS_CANCELLED = "CANCELLED";
    /** 被派了活但最终没轮到它做（比如简单任务不需要复核），记这个而不是 DONE。 */
    public static final String STATUS_SKIPPED = "SKIPPED";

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
