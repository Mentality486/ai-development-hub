package com.aihub.approval.service;

import com.aihub.agent.runtime.PermissionApprover;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * 把 ACP 的权限请求接到审批门上。
 *
 * <p>原来这里把 taskId / taskNo 写死传 null，理由是"run 表里没有 task_id"。
 * 那句话只说对了一半：run 表确实没有，但执行方（{@code TaskDispatcher}）知道
 * 自己正在跑哪个任务，一路传到这儿并不需要查库。代价是审批中心里每张单
 * 都只有一条命令原文，管理员看不出是谁在等 —— 实测 7 张单里 3 张就这么过期了。
 */
@Component
public class ApprovalGateApprover implements PermissionApprover {

    private final ApprovalGate gate;

    public ApprovalGateApprover(ApprovalGate gate) {
        this.gate = gate;
    }

    @Override
    public Verdict decide(JsonNode params, String root, Long runId, String agentKey,
                          Long taskId, String taskNo) {
        ApprovalGate.Verdict v = gate.gate(params, root, runId, taskId, taskNo, agentKey);
        if (v.allowed()) {
            return Verdict.allow(v.reason());
        }
        if (v.approval() != null) {
            return Verdict.waiting(v.approval().getApprovalNo(), v.reason());
        }
        return Verdict.deny(v.reason());
    }
}
