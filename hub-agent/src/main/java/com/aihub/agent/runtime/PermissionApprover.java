package com.aihub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 权限请求的最终裁决者。
 *
 * <p><b>为什么是接口而不是直接依赖审批模块</b>：{@code hub-approval} 依赖
 * {@code hub-agent}（要复用 {@link PermissionPolicy} 的判定），如果反过来让
 * {@code hub-agent} 依赖 {@code hub-approval} 就成了循环依赖。
 *
 * <p>所以这里只定契约，实现由上层组装：{@code hub-approval} 提供
 * {@code ApprovalGate} 的实现，Spring 在 {@code hub-server} 里把它注入进来。
 * 没有实现时（例如单独跑 hub-agent 的测试）走默认的"一律拒绝"，
 * 保持可测性与安全性 —— 缺省必须是拒绝，不是放行。
 */
public interface PermissionApprover {

    /**
     * 裁决一次权限请求。
     *
     * @param params   ACP 的 {@code session/request_permission} 参数
     * @param root     本次执行的工作目录
     * @param runId    执行 ID
     * @param agentKey 哪个 Agent 发起的
     * @param taskId   这次执行属于哪个任务，可为 null（手工在控制台跑的执行没有任务）
     * @param taskNo   任务编号（如 TASK-10001），可为 null
     *
     * <p><b>为什么要把任务身份一路传下来</b>：审批单落库时 task_id / task_no 一直
     * 传的是 null，于是审批中心只显示一条孤零零的命令原文，管理员既不知道
     * 是哪个任务、也不知道是谁在等 —— 实测 7 张单里有 3 张就这么过期了。
     * 这个信息 {@code TaskDispatcher} 本来就知道，没有理由不传到这儿。
     */
    Verdict decide(JsonNode params, String root, Long runId, String agentKey, Long taskId, String taskNo);

    /**
     * 裁决结果。
     *
     * @param allowed     是否放行
     * @param reason      给用户看的一句话（会写进执行日志）
     * @param pending     等待人工审批时非空，内容如"审批单 APR-10001"
     */
    record Verdict(boolean allowed, String reason, String pending) {
        public static Verdict allow(String reason) {
            return new Verdict(true, reason, null);
        }

        public static Verdict deny(String reason) {
            return new Verdict(false, reason, null);
        }

        public static Verdict waiting(String pendingRef, String reason) {
            return new Verdict(false, reason, pendingRef);
        }

        public boolean awaitingApproval() {
            return pending != null && !pending.isBlank();
        }
    }
}
