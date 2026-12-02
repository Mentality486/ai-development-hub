package com.aihub.approval.service;

import com.aihub.agent.runtime.PermissionApprover;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * 把 {@link ApprovalGate} 适配成 {@link PermissionApprover}。
 *
 * <p><b>为什么需要这个适配器</b>：{@code hub-agent} 不能反向依赖 {@code hub-approval}
 * （后者依赖前者，会成环）。所以 {@code hub-agent} 只定义接口，由这边实现，
 * Spring 在 {@code hub-server} 组装时注入进去。
 *
 * <p>这样做的好处是 {@code hub-agent} 保持可独立测试 —— 没有实现时它就是
 * "危险命令一律拒绝"的保守行为，不会因为缺了审批模块而放行任何东西。
 */
@Component
public class ApprovalGateApprover implements PermissionApprover {

    private final ApprovalGate gate;

    public ApprovalGateApprover(ApprovalGate gate) {
        this.gate = gate;
    }

    @Override
    public Verdict decide(JsonNode params, String root, Long runId, String agentKey) {
        // 任务上下文目前从 run 反查不到（run 表里没有 task_id），
        // 所以这里先传 null —— 审批单仍能建，只是 task_no 为空。
        // 等任务调度把 taskNo 透传到 run 上下文后再补上，不做假关联。
        ApprovalGate.Verdict v = gate.gate(params, root, runId, null, null, agentKey);
        if (v.allowed()) {
            return Verdict.allow(v.reason());
        }
        if (v.approval() != null) {
            // 挂起等审批：pending 里放单号，日志与页面都要能看到是哪一张
            return Verdict.waiting(v.approval().getApprovalNo(), v.reason());
        }
        return Verdict.deny(v.reason());
    }
}
