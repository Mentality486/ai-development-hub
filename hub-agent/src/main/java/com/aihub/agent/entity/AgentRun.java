package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 一次 Agent 执行。对应表 agent_run。 */
@Data
@TableName("agent_run")
public class AgentRun {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外编号 RUN-10001 */
    private String runNo;
    private Long sessionId;
    private Long agentId;
    private String agentKey;
    private String prompt;

    /** QUEUED / RUNNING / SUCCESS / FAILED / CANCELLED / TIMEOUT */
    private String status;
    /** end_turn / cancelled / max_tokens ... */
    private String stopReason;
    private String output;
    private String error;

    private Integer inputTokens;
    private Integer outputTokens;
    private Integer totalTokens;
    private BigDecimal costAmount;

    /** 以下四项由工作区守卫实测得出，不取 Agent 自述 */
    private Integer filesChanged;
    private Integer addedLines;
    private Integer deletedLines;
    private String outOfBoundFiles;

    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private Long durationMs;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_TIMEOUT = "TIMEOUT";

    public boolean isTerminal() {
        return STATUS_SUCCESS.equals(status) || STATUS_FAILED.equals(status)
                || STATUS_CANCELLED.equals(status) || STATUS_TIMEOUT.equals(status);
    }
}
