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

    /**
     * 上一轮复核否决的原话，执行下一轮时拼进 prompt。
     *
     * <p><b>为什么需要这一列</b>：复核判「有问题」→ {@code failTask} → 自动换将 →
     * {@code retry()} 把步骤重置成 PENDING，新 Agent 拿到的 prompt 还是原来那一句
     * 需求，<b>完全不知道上一轮为什么没过</b>。于是它做出同样的改动，复核者看到
     * 同样的代码、给出同样的否决，三轮之后任务 FAILED，改动停在任务分支上。
     *
     * <p>实测 TASK-10135：三次复核全部指向同一个真 bug（判「合格」时
     * {@code recordNote} 置 null，MyBatis-Plus 默认 NOT_NULL 策略让
     * {@code updateById} 跳过该字段，上一轮写的记录事项清不掉），
     * 而三次执行者都没改那一处 —— 不是它不肯改，是它从没被告知过。
     *
     * <p>只在复核否决时写入，任务成功时清空。只留最新一轮：复核者看的是当前代码，
     * 最新判断覆盖之前的；更早几轮的原话在 {@code hub_task_log} 里能翻到。
     */
    private String reviewFeedback;

    /** SUCCESS/FAILED/SKIPPED */
    private String buildResult;
    /** SUCCESS/FAILED/SKIPPED */
    private String testResult;
    private String diffStat;

    /**
     * 正在等待的审批单号，{@code null} 表示没在等。
     *
     * <p>挂起时写入、批复（通过/驳回/过期/取消）时清空。放在任务行上而不是只留内存，
     * 是因为 Hub 重启会把等着的任务丢掉；重启后靠这一列能把它接回队列，
     * 而不是让用户看到一个永远停在"待审批"的记录。
     */
    private String pendingApprovalNo;

    /**
     * 本地提交的 sha。null = 这个任务没有提交（或提交失败）。
     *
     * <p>只记 sha 不记整段 commit 内容：交付物表 {@code hub_task_delivery} 里已有
     * 提交说明，这里只是给列表页一个"有没有提交"的快速判断。
     */
    private String commitSha;

    /**
     * 工作区被回收的时间。null = 还在磁盘上。
     *
     * <p>为什么要显式记一笔而不是"看目录在不在"：目录可能被人手工删掉，
     * 那时库里还写着路径、页面还显示着"工作区：/home/.../worktrees/task-xxx"，
     * 而那个路径早就没了 —— 实测就有三个任务的 worktree_path 是死链。
     * 记时间戳之后，「什么时候回收的」有据可查，「要不要再回收」也不用猜。
     */
    private LocalDateTime worktreeCleanedAt;

    /**
     * 合并回默认分支的结果：{@code MERGED} / {@code SKIPPED} / {@code FAILED}。
     *
     * <p>null 表示这个任务跑的时候还没有这个能力（历史任务），不是"没合并"。
     * 三种取值的区别是给人看的：MERGED 是真进主分支了，SKIPPED 是按配置不合并
     * 或没有改动，FAILED 是试过但快进不了 —— 需要人看一眼。
     */
    private String mergeStatus;

    /** 合并后目标分支的 HEAD；只有 {@code MERGED} 时非空。 */
    private String mergeSha;

    /** 一句话说明合到了哪个分支 / 为什么没合。 */
    private String mergeNote;

    private LocalDateTime mergedAt;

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
