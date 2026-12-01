package com.aihub.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** Agent 注册信息。对应表 agent_registry。 */
@Data
@TableName("agent_registry")
public class AgentRegistry {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 稳定标识：claude-code / codex / opencode */
    private String agentKey;
    private String displayName;
    /** CLAUDE_CODE / CODEX / OPENCODE / ACP / HTTP / CLI */
    private String agentType;
    /** WSL 绝对路径，绝不依赖 PATH */
    private String executablePath;
    private String version;
    private String model;
    /** ACP / CLI / HTTP */
    private String protocol;
    /** 拉起 ACP 服务的完整命令（可能带子命令，如 opencode acp） */
    private String acpCommand;
    /** ACP 适配器可执行文件（Claude / Codex 需要独立适配器） */
    private String acpAdapterPath;

    /** 九状态：NOT_INSTALLED/INSTALLED/UNAUTHENTICATED/CONNECTABLE/ONLINE/BUSY/OFFLINE/ERROR/UNSUPPORTED */
    private String status;
    /** UNKNOWN/AUTHENTICATED/UNAUTHENTICATED/NOT_REQUIRED */
    private String authStatus;
    private String authMethod;

    private Integer maxConcurrency;
    private Integer currentSessions;
    private Integer successCount;
    private Integer failCount;

    private String workDir;
    private LocalDateTime lastHeartbeatAt;
    private LocalDateTime lastCheckedAt;
    private String lastError;
    private Boolean enabled;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
