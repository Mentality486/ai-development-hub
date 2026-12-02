package com.aihub.approval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批单。对应表 hub_approval。
 *
 * <p><b>它兑现的是 {@code PermissionPolicy} 注释里那句承诺</b>：
 * "危险命令一律拒绝并留痕，等第七阶段接入审批中心后再改成'挂起等人批'"。
 *
 * <p>为什么要从"一律拒绝"升级成"挂起等人批"：现在的做法遇到 {@code git push}
 * 这类命令会直接回 {@code cancelled}，Agent 只能放弃。但有些操作人就是想做的
 * （比如任务做完后允许 push 到自己的分支），一律拒绝等于逼人绕开系统。
 *
 * <p>状态机：{@code PENDING} → {@code APPROVED} / {@code REJECTED} / {@code EXPIRED} / {@code CANCELLED}。
 * 只有 PENDING 算"等人处理"，其余都是终态 —— 终态不可再改，要改只能重新申请。
 */
@Data
@TableName("hub_approval")
public class Approval {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 审批单号，如 APR-10001。 */
    private String approvalNo;

    private Long taskId;

    /** 任务号快照：不 join 就能显示，任务被删了也还能追溯。 */
    private String taskNo;

    private Long runId;

    private Long projectId;

    /** DANGEROUS_COMMAND / PUSH / MERGE_MAIN / DEPLOY / DB_WRITE / FILE_DELETE / OTHER */
    private String requestType;

    private String title;

    /** 完整内容：命令原文、diff、SQL 等。 */
    private String detail;

    /** LOW / MEDIUM / HIGH / CRITICAL。高风险在微信里要二次确认。 */
    private String riskLevel;

    /** 命中的危险规则片段 —— 有它才能回答"为什么这条要审批"。 */
    private String matchedRule;

    /** AGENT（执行中触发）或 USER（人工提交）。 */
    private String requesterType;

    /** 发起方：agent_key 或用户名。 */
    private String requester;

    /** PENDING / APPROVED / REJECTED / EXPIRED / CANCELLED */
    private String status;

    /**
     * 幂等键。
     *
     * <p>同一次执行里同一条危险命令可能被 Agent 反复请求（它重试时）。
     * 没有幂等键会生成一堆重复审批单，人点不过来。数据库上是唯一索引。
     */
    private String dedupKey;

    /** 超时时间。到点自动 EXPIRED —— 挂起的任务会一直占着 Agent 会话。 */
    private LocalDateTime expireAt;

    private String decidedBy;

    private LocalDateTime decidedAt;

    private String decisionNote;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_EXPIRED = "EXPIRED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String RISK_LOW = "LOW";
    public static final String RISK_MEDIUM = "MEDIUM";
    public static final String RISK_HIGH = "HIGH";
    public static final String RISK_CRITICAL = "CRITICAL";

    public static final String TYPE_DANGEROUS_COMMAND = "DANGEROUS_COMMAND";
    public static final String TYPE_PUSH = "PUSH";
    public static final String TYPE_MERGE_MAIN = "MERGE_MAIN";
    public static final String TYPE_DEPLOY = "DEPLOY";
    public static final String TYPE_DB_WRITE = "DB_WRITE";
    public static final String TYPE_FILE_DELETE = "FILE_DELETE";
    public static final String TYPE_OTHER = "OTHER";

    public static final String REQUESTER_AGENT = "AGENT";
    public static final String REQUESTER_USER = "USER";

    /** 只有 PENDING 是"活的"，其余都已是终态。 */
    public boolean pending() {
        return STATUS_PENDING.equals(status);
    }

    public boolean terminal() {
        return status != null && !STATUS_PENDING.equals(status);
    }

    /** 是否已过期（数据库状态可能还没被清理，这里看时间做二次判断）。 */
    public boolean expiredByTime() {
        return pending() && expireAt != null && LocalDateTime.now().isAfter(expireAt);
    }
}
