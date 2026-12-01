package com.aihub.task.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 任务步骤。对应表 hub_task_step。dependsOn 为空表示可立即执行。 */
@Data
@TableName("hub_task_step")
public class TaskStep {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;
    private Integer seq;
    private String title;
    private String description;
    private Long agentId;

    /** PENDING/RUNNING/SUCCESS/FAILED/SKIPPED */
    private String status;

    /** 依赖的前置 seq，逗号分隔。为空即可立即执行 */
    private String dependsOn;

    private String outputSummary;
    private String errorMessage;
    /** 关联 agent_run.id，点开步骤直接看那段执行日志 */
    private Long runId;

    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String SKIPPED = "SKIPPED";
}
