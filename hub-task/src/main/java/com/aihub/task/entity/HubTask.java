package com.aihub.task.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 任务。对应表 hub_task。一个用户需求 = 一条记录。 */
@Data
@TableName("hub_task")
public class HubTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外编号 TASK-10001，由自增主键推导，重启不重号 */
    private String taskNo;
    private String title;
    /** 用户原始需求，一字不改（需求强制要求可追溯） */
    private String rawRequirement;

    /** CODE_CHANGE/BUG_FIX/CODE_REVIEW/TESTING/ANALYSIS/DOCUMENT/OTHER */
    private String taskType;
    /** SIMPLE/MEDIUM/COMPLEX */
    private String complexity;

    private Long projectId;
    private Long conversationId;
    /** 发起人；微信通道下由白名单映射得到，不信任消息体里的自称 */
    private Long userId;
    private Long parentTaskId;

    private Long primaryAgentId;
    /** 协作 Agent id，逗号分隔 */
    private String collaboratorAgentIds;

    /** 十态，见 {@link TaskStatus} */
    private String status;

    /** 越小越先。默认 50，用户可插队 */
    private Integer priority;

    private String analysisSummary;
    /** 调度决策原因：为什么选这个 Agent、为什么这个复杂度 */
    private String dispatchReason;

    private String worktreePath;
    private String branchName;

    private String resultSummary;
    private String errorMessage;

    /** SUCCESS/FAILED/SKIPPED */
    private String buildResult;
    /** SUCCESS/FAILED/SKIPPED */
    private String testResult;
    private String diffStat;

    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private Integer timeoutSeconds;
    private Integer retryCount;
    private Integer maxRetry;

    /** 幂等键：微信重复投递同一消息时不重复建任务 */
    private String requestId;

    private Integer version;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
