package com.aihub.approval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批动作流水。对应表 hub_approval_action。
 *
 * <p><b>为什么单独一张表而不是在主表上记一个"最后操作人"</b>：一次审批可能被多次操作
 * （先批了、后来撤销、再驳回）。每次都记一行，永远不覆盖 —— 审计要的是完整轨迹，
 * 不是最终状态。
 *
 * <p>{@code fromStatus} / {@code toStatus} 存动作发生时的状态快照，
 * 这样即使主表后来被改过，也能回放"当时是从什么状态变成什么状态"。
 */
@Data
@TableName("hub_approval_action")
public class ApprovalAction {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long approvalId;

    /** APPROVE / REJECT / EXPIRE / CANCEL */
    private String action;

    /** 操作人；系统自动动作为 SYSTEM。 */
    private String operator;

    private String note;

    private String fromStatus;

    private String toStatus;

    private LocalDateTime createdAt;

    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_REJECT = "REJECT";
    public static final String ACTION_EXPIRE = "EXPIRE";
    public static final String ACTION_CANCEL = "CANCEL";

    /**
     * 又有一条同类请求并进了这张单。
     *
     * <p>存在意义是让审计能回答"这张单为什么批了五条命令" ——
     * 聚合之后单子上是多条命令，只留最终结论的话，事后看不出中间还发生过什么。
     */
    public static final String ACTION_MERGE = "MERGE";
    public static final String OPERATOR_SYSTEM = "SYSTEM";

    /**
     * Agent 自己触发的动作（不是人点的）。
     *
     * <p>目前只有"合并同类请求"用它 —— 那一步不是任何人的决定，
     * 记成某个人的名字会让人以为是操作痕迹，记成 SYSTEM 又会和超时清理混在一起。
     */
    public static final String OPERATOR_AGENT = "AGENT";
}
