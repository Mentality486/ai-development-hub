package com.aihub.system.audit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 操作审计日志。对应表 hub_audit_log。
 *
 * <p><b>为什么这条记录必须存在</b>：系统里 AI 能执行 shell、能改代码、能发消息。
 * 出事的时候（改错了文件、发了不该发的消息、批了不该批的单）唯一能回答
 * "谁在什么时候让它干的"就是这张表。所以它是**只追加**的 ——
 * 没有 update、没有 delete，任何修改历史的入口都不提供。
 *
 * <p><b>为什么不记录完整请求体</b>：请求里夹带 token 是常态，
 * 存原文等于把凭据抄进日志。这里只存摘要（见 {@code AuditService.brief}）。
 */
@Data
@TableName("hub_audit_log")
public class AuditLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 操作人登录名；未登录场景记来源标识（如微信 openid）。 */
    private String operator;

    private Long operatorId;

    /** 见 {@code ACTION_*} 常量。 */
    private String action;

    /** 见 {@code TARGET_*} 常量。 */
    private String targetType;

    /** 资源标识：任务用 taskNo，Agent 用 agentKey，项目用 projectNo。 */
    private String targetId;

    /** 一句话摘要，列表页直接展示。 */
    private String summary;

    private String detail;

    /** 见 {@code RESULT_*} 常量。 */
    private String result;

    private String failReason;

    /** WEB / API / WECHAT / SYSTEM / SCHEDULER。 */
    private String source;

    private String ip;

    private String userAgent;

    /** 同一请求内的多条审计共用，便于串起来看。 */
    private String requestId;

    private Long durationMs;

    private LocalDateTime createdAt;

    // ---------- 动作 ----------
    public static final String ACTION_CREATE = "CREATE";
    public static final String ACTION_UPDATE = "UPDATE";
    public static final String ACTION_DELETE = "DELETE";
    public static final String ACTION_EXECUTE = "EXECUTE";
    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_REJECT = "REJECT";
    public static final String ACTION_CANCEL = "CANCEL";
    public static final String ACTION_RETRY = "RETRY";
    public static final String ACTION_LOGIN = "LOGIN";
    public static final String ACTION_LOGOUT = "LOGOUT";
    public static final String ACTION_EXPORT = "EXPORT";

    // ---------- 资源 ----------
    public static final String TARGET_TASK = "TASK";
    public static final String TARGET_AGENT = "AGENT";
    public static final String TARGET_PROJECT = "PROJECT";
    public static final String TARGET_CHANNEL = "CHANNEL";
    public static final String TARGET_MEMORY = "MEMORY";
    public static final String TARGET_APPROVAL = "APPROVAL";
    public static final String TARGET_PROVIDER = "PROVIDER";
    public static final String TARGET_IDENTITY = "IDENTITY";
    public static final String TARGET_USER = "USER";
    public static final String TARGET_RUNTIME = "RUNTIME";

    // ---------- 结果 ----------
    public static final String RESULT_SUCCESS = "SUCCESS";
    /** 执行了但失败了。 */
    public static final String RESULT_FAILED = "FAILED";
    /** 被权限或安全策略拦下，根本没执行。与 FAILED 分开，前者是"做错了"，后者是"没让做"。 */
    public static final String RESULT_DENIED = "DENIED";

    // ---------- 来源 ----------
    public static final String SOURCE_WEB = "WEB";
    public static final String SOURCE_API = "API";
    public static final String SOURCE_WECHAT = "WECHAT";
    public static final String SOURCE_SYSTEM = "SYSTEM";
    public static final String SOURCE_SCHEDULER = "SCHEDULER";

    /** 系统自动动作（定时任务、进程恢复）的操作人名。 */
    public static final String OPERATOR_SYSTEM = "SYSTEM";
}
