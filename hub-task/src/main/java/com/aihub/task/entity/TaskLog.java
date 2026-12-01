package com.aihub.task.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 任务日志。对应表 hub_task_log。与 agent_run_log 分表：这里记任务级事件，那里记 Agent 级流式日志。 */
@Data
@TableName("hub_task_log")
public class TaskLog {

    public static final String TYPE_STATE = "STATE";
    public static final String TYPE_AGENT = "AGENT";
    public static final String TYPE_TOOL = "TOOL";
    public static final String TYPE_BUILD = "BUILD";
    public static final String TYPE_TEST = "TEST";
    public static final String TYPE_SYSTEM = "SYSTEM";
    /** 调度决策：为什么选这个 Agent，必须留痕 */
    public static final String TYPE_DECISION = "DECISION";

    public static final String LEVEL_INFO = "INFO";
    public static final String LEVEL_WARN = "WARN";
    public static final String LEVEL_ERROR = "ERROR";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;
    private Long stepId;
    /** STATE/AGENT/TOOL/BUILD/TEST/SYSTEM/DECISION */
    private String logType;
    /** INFO/WARN/ERROR */
    private String level;
    private String content;

    private LocalDateTime createdAt;
}
