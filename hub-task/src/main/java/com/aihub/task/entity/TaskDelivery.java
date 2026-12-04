package com.aihub.task.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 任务交付物：改动清单、diff 全文、本地提交。
 *
 * <p><b>为什么单独一张表</b>：diff 是体积不可控的大字段（一次重构几十万字符），
 * 而 {@code hub_task} 是列表页的主表，每翻一页都要读它。大字段放进主表，
 * 「列一下任务」就会跟着拖出几百 KB 文本。拆开之后列表页不碰它，详情页需要时才查。
 *
 * <p>一个任务一行（{@code uk_delivery_task}）。交付物的语义是"最终结果"不是流水账，
 * 重试覆盖这一行而不是追加 —— 用户要看的是这次的结果，不是历史上试了几次。
 */
@Data
@TableName("hub_task_delivery")
public class TaskDelivery {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long taskId;

    /** 冗余一份任务号：按号查询时不用回连主表。 */
    private String taskNo;

    /** 改动清单，每行一个「状态字母 + 路径」，来自 {@code git diff --cached --name-status}。 */
    private String changedFiles;

    /** diff 全文。超长时截断，截断与否看 {@link #diffTruncated}。 */
    private String diffContent;

    /** 1 = diff 被截断，只看得到前一部分。 */
    private Integer diffTruncated;

    private Integer addedLines;

    private Integer deletedLines;

    /** 本地提交的 sha，null = 没有提交。 */
    private String commitSha;

    private String commitMessage;

    private LocalDateTime committedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** diff 最多存这么多字符。与 {@code AgentExecutionService} 存 run 输出用同一量级。 */
    public static final int DIFF_MAX_CHARS = 200_000;

    public boolean truncated() {
        return diffTruncated != null && diffTruncated == 1;
    }
}
