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

    /**
     * 上次探测到的、实际生效的模型（只读）。
     *
     * <p>这是结果不是入参：想改模型请改 {@link #modelOverride}。执行时若 override 为 null，
     * 才回落到全局默认（hub.model-relay.model）。
     */
    private String model;

    /**
     * 用户为该 Agent 单独指定的模型，null 表示跟随全局默认。
     *
     * <p>曾经 model 是全局常量，导致三个 Agent 只能共用一个模型、页面上也改不动。
     * 单独一个字段是为了让"我指定的"和"实际跑的"能对照，排查"改了没生效"时有据可查。
     */
    private String modelOverride;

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

    /**
     * 信任级别：STRICT / STANDARD / TRUSTED，决定这个 Agent 的哪些动作还需要人工审批。
     *
     * <p>为什么按 Agent 分而不是全局一个档：OPENCODE 会自己改文件、自己跑构建，
     * 与一个只用来做代码分析的 Agent，需要的监管强度本来就不同。
     * 全局一个档的话，为了管住前者就得连后者一起管，于是所有人都去关审批。
     *
     * <p>读不到或拼错时按 STANDARD 处理（见 {@code TrustLevel.of}），
     * 绝不因为读不懂配置就放开 —— 配置坏了应该是更严，不是更松。
     */
    private String trustLevel;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
