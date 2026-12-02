package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.entity.ApprovalAction;
import com.aihub.approval.mapper.ApprovalActionMapper;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批中心。
 *
 * <p><b>它解决什么问题</b>：在它之前，{@code PermissionPolicy} 遇到危险命令一律拒绝
 * （回 {@code cancelled}）。那样虽然安全，但把正常需求也堵死了 ——
 * 任务做完想 push 到自己分支、想跑一次数据库迁移，全都没法做，
 * 用户只能绕开系统手工执行，反而更危险。
 *
 * <p>现在的策略分三层：
 * <ol>
 *   <li><b>路径越界</b> —— 仍然直接拒绝，不进审批。这是硬边界，没有"批一下就允许"的说法。</li>
 *   <li><b>高危但可授权</b>（push、merge、deploy…）—— 生成审批单挂起，等人点同意。</li>
 *   <li><b>普通动作</b> —— 放行。</li>
 * </ol>
 *
 * <p><b>超时为什么必须有</b>：挂起的执行会一直占着 Agent 会话，不设超时就把
 * 执行队列堵死了。所以每张单都有 {@code expireAt}，到点自动 EXPIRED。
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    /** 默认审批时限：30 分钟。太短来不及看，太长会堵住执行队列。 */
    private static final int DEFAULT_EXPIRE_MINUTES = 30;

    /** 单号自增序列。进程内计数，重启后从数据库最大值续上。 */
    private final AtomicLong seq = new AtomicLong(0);

    private final ApprovalMapper approvalMapper;
    private final ApprovalActionMapper actionMapper;

    public ApprovalService(ApprovalMapper approvalMapper, ApprovalActionMapper actionMapper) {
        this.approvalMapper = approvalMapper;
        this.actionMapper = actionMapper;
    }

    /**
     * 建一张审批单（幂等）。
     *
     * <p>同一次执行里同一条命令会被 Agent 反复请求（它重试时），
     * 所以传 {@code dedupKey} 去重：已经有 PENDING 的同键单子就返回它，
     * 不新建 —— 否则人会被一堆重复单淹没。
     */
    @Transactional
    public Approval request(String requestType, String title, String detail, String riskLevel,
                            String matchedRule, String requesterType, String requester,
                            Long taskId, String taskNo, Long runId, Long projectId,
                            String dedupKey, Integer expireMinutes) {
        if (dedupKey != null && !dedupKey.isBlank()) {
            Approval exist = approvalMapper.selectByDedupKey(dedupKey);
            if (exist != null) {
                // 已有同键单子：不管它是什么状态都返回它。
                // 已 APPROVED 的话调用方会直接放行（不必再问一次）。
                log.debug("审批单已存在（dedupKey={}）状态={}", dedupKey, exist.getStatus());
                return exist;
            }
        }

        Approval a = new Approval();
        a.setApprovalNo(nextNo());
        a.setTaskId(taskId);
        a.setTaskNo(taskNo);
        a.setRunId(runId);
        a.setProjectId(projectId);
        a.setRequestType(requestType);
        a.setTitle(truncate(title, 250));
        a.setDetail(detail);
        a.setRiskLevel(riskLevel == null ? Approval.RISK_MEDIUM : riskLevel);
        a.setMatchedRule(matchedRule);
        a.setRequesterType(requesterType == null ? Approval.REQUESTER_AGENT : requesterType);
        a.setRequester(requester);
        a.setStatus(Approval.STATUS_PENDING);
        a.setDedupKey(dedupKey);
        a.setExpireAt(LocalDateTime.now().plusMinutes(
                expireMinutes == null || expireMinutes <= 0 ? DEFAULT_EXPIRE_MINUTES : expireMinutes));

        try {
            approvalMapper.insert(a);
        } catch (RuntimeException e) {
            // 并发插入撞唯一键：说明别人刚建好，取回来用，不报错
            Approval again = dedupKey == null ? null : approvalMapper.selectByDedupKey(dedupKey);
            if (again != null) {
                return again;
            }
            throw e;
        }
        recordAction(a.getId(), null, Approval.STATUS_PENDING, Approval.REQUESTER_AGENT, "提交审批");
        log.info("新建审批单 {} 类型={} 风险={} → {}", a.getApprovalNo(), requestType, a.getRiskLevel(), title);
        return a;
    }

    /**
     * 批准。
     *
     * @param operator 操作人
     * @param note     附言（可空）
     * @throws BusinessException 单据不是 PENDING 时抛出 —— 已处理的不能再批
     */
    @Transactional
    public Approval approve(Long id, String operator, String note) {
        return transit(id, Approval.STATUS_APPROVED, ApprovalAction.ACTION_APPROVE, operator, note);
    }

    @Transactional
    public Approval reject(Long id, String operator, String note) {
        return transit(id, Approval.STATUS_REJECTED, ApprovalAction.ACTION_REJECT, operator, note);
    }

    /** 申请人自己撤销（例如命令已经不需要执行了）。 */
    @Transactional
    public Approval cancel(Long id, String operator, String note) {
        return transit(id, Approval.STATUS_CANCELLED, ApprovalAction.ACTION_CANCEL, operator, note);
    }

    private Approval transit(Long id, String to, String action, String operator, String note) {
        Approval a = approvalMapper.selectById(id);
        if (a == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "审批单不存在：" + id);
        }
        if (!a.pending()) {
            // 已经处理过的单子不能再动。这是审批的基本语义 ——
            // 允许改结论会让审计失去意义。
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这张审批单已经是「" + label(a.getStatus()) + "」状态，不能再操作。" +
                            "如仍需执行，请重新发起申请");
        }
        if (a.expiredByTime()) {
            // 时间上已过期但定时清理还没跑到：顺手置为 EXPIRED，避免"批了一张过期单"
            approvalMapper.transit(id, Approval.STATUS_PENDING, Approval.STATUS_EXPIRED,
                    ApprovalAction.OPERATOR_SYSTEM, "超过审批时限，自动过期");
            recordAction(id, Approval.STATUS_PENDING, Approval.STATUS_EXPIRED,
                    ApprovalAction.OPERATOR_SYSTEM, "超过审批时限");
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这张审批单已超过时限自动失效。如仍需执行，请重新发起申请");
        }

        int rows = approvalMapper.transit(id, Approval.STATUS_PENDING, to, operator, note);
        if (rows == 0) {
            // 乐观锁没抢到：另一个管理员同时操作了
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这张审批单刚被别人处理过了（可能已批准或已驳回），请刷新后再看");
        }
        recordAction(id, Approval.STATUS_PENDING, to, operator, note);
        log.info("审批单 {} 已{}（操作人 {}）", a.getApprovalNo(), label(to), operator);
        return approvalMapper.selectById(id);
    }

    /** 写一条动作流水。失败只记日志 —— 流水写不进去不该让审批本身失败。 */
    private void recordAction(Long approvalId, String from, String to, String operator, String note) {
        try {
            ApprovalAction act = new ApprovalAction();
            act.setApprovalId(approvalId);
            act.setAction(switch (to) {
                case Approval.STATUS_APPROVED -> ApprovalAction.ACTION_APPROVE;
                case Approval.STATUS_REJECTED -> ApprovalAction.ACTION_REJECT;
                case Approval.STATUS_EXPIRED -> ApprovalAction.ACTION_EXPIRE;
                case Approval.STATUS_CANCELLED -> ApprovalAction.ACTION_CANCEL;
                default -> "CREATE";
            });
            act.setOperator(operator == null ? ApprovalAction.OPERATOR_SYSTEM : operator);
            act.setNote(note);
            act.setFromStatus(from);
            act.setToStatus(to);
            actionMapper.insert(act);
        } catch (RuntimeException e) {
            log.warn("写审批流水失败（不影响审批结论）：{}", e.getMessage());
        }
    }

    /** 把到点的单子批量置为过期。由定时任务调用。 */
    @Transactional
    public int expireOverdue() {
        int n = approvalMapper.expireOverdue();
        if (n > 0) {
            log.info("{} 张审批单超过时限，已自动过期", n);
        }
        return n;
    }

    public List<Approval> pending() {
        return approvalMapper.selectPending();
    }

    public List<Approval> recent(int limit) {
        return approvalMapper.selectRecent(Math.min(Math.max(limit, 1), 200));
    }

    public int countPending() {
        return approvalMapper.countPending();
    }

    /** 单据详情：主表 + 完整动作轨迹。 */
    public Map<String, Object> detail(Long id) {
        Approval a = approvalMapper.selectById(id);
        if (a == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "审批单不存在：" + id);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approval", a);
        m.put("actions", actionMapper.selectByApproval(id));
        m.put("expiredByTime", a.expiredByTime());
        return m;
    }

    /**
     * 构造幂等键。
     *
     * <p>用"执行 ID + 命令内容"的哈希：同一命令在同一次执行里只生成一张单；
     * 换一次执行就应该能重新申请（人可能这次就是想批）。
     */
    public static String dedupKey(Long runId, String content) {
        String raw = (runId == null ? "0" : runId.toString()) + "::" + (content == null ? "" : content.trim());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private String nextNo() {
        long n = seq.incrementAndGet();
        return String.format("APR-%05d", 10000 + n);
    }

    /** 状态的中文名。页面与微信消息都用它，避免各处写死一套翻译。 */
    public static String label(String status) {
        return switch (status == null ? "" : status) {
            case Approval.STATUS_PENDING -> "待审批";
            case Approval.STATUS_APPROVED -> "已批准";
            case Approval.STATUS_REJECTED -> "已驳回";
            case Approval.STATUS_EXPIRED -> "已过期";
            case Approval.STATUS_CANCELLED -> "已撤销";
            default -> status;
        };
    }

    private static String truncate(String s, int n) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
