package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** ACP 会话。对应表 agent_session。一个会话 = 一个长驻 ACP 子进程 + 一个 sessionId。 */
@Data
@TableName("agent_session")
public class AgentSession {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外稳定标识（UUID），不暴露自增主键 */
    private String sessionKey;
    private Long agentId;
    private String agentKey;
    /** ACP session/new 返回的 sessionId */
    private String acpSessionId;
    private Integer protocolVersion;
    /** 会话协商出的模型，来自 configOptions 中 category=model 的 currentValue */
    private String model;
    private String mode;
    /** 必须是 WSL Linux 路径 */
    private String cwd;

    /** CREATED / ACTIVE / BUSY / CLOSED / ERROR */
    private String status;
    private Integer runCount;
    private String title;
    private String lastError;

    private LocalDateTime createdAt;
    private LocalDateTime lastActiveAt;
    private LocalDateTime closedAt;

    public static final String STATUS_CREATED = "CREATED";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_BUSY = "BUSY";
    public static final String STATUS_CLOSED = "CLOSED";
    public static final String STATUS_ERROR = "ERROR";

    /** 是否可以接受新任务：同一会话同时只允许一个 prompt 在跑。 */
    public boolean canAcceptRun() {
        return STATUS_ACTIVE.equals(status) || STATUS_CREATED.equals(status);
    }
}
