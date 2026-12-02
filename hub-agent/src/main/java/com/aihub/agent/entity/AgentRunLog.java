package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 执行日志。对应表 agent_run_log。大文本独立存储，避免主表膨胀。 */
@Data
@TableName("agent_run_log")
public class AgentRunLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long runId;
    /** 同一 run 内自增序号，保证回放有序 */
    private Integer seq;

    /** LIFECYCLE / MESSAGE / THOUGHT / TOOL / PERMISSION / USAGE / ERROR / FS / NOTICE */
    private String kind;
    private String content;
    private LocalDateTime createdAt;

    public static final String KIND_LIFECYCLE = "LIFECYCLE";
    public static final String KIND_MESSAGE = "MESSAGE";
    public static final String KIND_THOUGHT = "THOUGHT";
    public static final String KIND_TOOL = "TOOL";
    public static final String KIND_PERMISSION = "PERMISSION";
    public static final String KIND_USAGE = "USAGE";
    public static final String KIND_ERROR = "ERROR";
    public static final String KIND_FS = "FS";
    /**
     * Agent 自己吐的启动告警/环境提示，已从正文里剥离。
     *
     * <p>单独一类而不是混进 MESSAGE：正文要干净（微信上直接给人看），
     * 但排障时又需要知道"模型元数据缺失"这类提示确实出现过。
     */
    public static final String KIND_NOTICE = "NOTICE";
}
