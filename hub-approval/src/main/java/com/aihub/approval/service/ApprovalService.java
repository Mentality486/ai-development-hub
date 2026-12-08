package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.entity.ApprovalAction;
import com.aihub.approval.mapper.ApprovalActionMapper;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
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
import org.springframework.beans.factory.ObjectProvider;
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

    /**
     * 单号自增序列。
     *
     * <p><b>初值必须从数据库最大号续上</b>：原来固定从 0 起，每次重启都会重新发
     * {@code APR-10001}，而库里已经有一张 → 撞 {@code uk_approval_no} 唯一键，
     * 建单直接 500。重启一次就复发一次，越用越容易撞。
     *
     * <p>用 {@link AtomicLong} 因为 {@code nextNo()} 会被多线程调用（微信入站、定时任务、HTTP）。
     * 这里不追求跨进程唯一 —— 单实例部署，且表上有唯一键兜底；
     * 真需要多实例时应该换成数据库序列或雪花号，不是加锁。
     */
    private final AtomicLong seq = new AtomicLong(-1);

    private final ApprovalMapper approvalMapper;
    private final ApprovalActionMapper actionMapper;
    private final ObjectProvider<SettingReader> settingReaderProvider;

    /**
     * 发领域事件用。可空 —— 单测直接 new 时不传（{@code ApprovalServiceTest} 等按两参构造）。
     *
     * <p>没有它照常能建单、能批，只是没人会在微信里被叫一声。
     */
    private final org.springframework.context.ApplicationEventPublisher events;

    public ApprovalService(ApprovalMapper approvalMapper, ApprovalActionMapper actionMapper) {
        this(approvalMapper, actionMapper, null, null);
    }

    /**
     * 三参构造器：只配审批时限，不发事件。
     *
     * <p>留给 {@code ApprovalExpireConfigTest} 这类只关心超时计算的用例 ——
     * 它们不需要"建单后喊一声"，硬塞一个事件发布器反而要在测试里造一个假的。
     */
    public ApprovalService(ApprovalMapper approvalMapper, ApprovalActionMapper actionMapper,
                           ObjectProvider<SettingReader> settingReaderProvider) {
        this(approvalMapper, actionMapper, settingReaderProvider, null);
    }

    /**
     * @param settingReaderProvider 可空。单测直接 new 时不传，走 {@link #DEFAULT_EXPIRE_MINUTES}。
     *
     * <p><b>这个 {@code @Autowired} 不能省</b>：两个构造器并存时 Spring 无法选择，
     * 会报 {@code No default constructor found} 让应用起不来。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalService(ApprovalMapper approvalMapper, ApprovalActionMapper actionMapper,
                           ObjectProvider<SettingReader> settingReaderProvider,
                           org.springframework.context.ApplicationEventPublisher events) {
        this.approvalMapper = approvalMapper;
        this.actionMapper = actionMapper;
        this.settingReaderProvider = settingReaderProvider;
        this.events = events;
    }

    /**
     * 当前生效的审批时限（分钟），每次建单现读。
     *
     * <p>不在字段里缓存：改完配置后下一张单就该按新值算。这里漏掉的表现很隐蔽 ——
     * 页面显示"有效期 10 分钟"，实际还是 30 分钟，只有等到快超时才发现对不上。
     */
    private int expireMinutes() {
        if (settingReaderProvider == null) {
            return DEFAULT_EXPIRE_MINUTES;
        }
        SettingReader r = settingReaderProvider.getIfAvailable();
        int minutes = r == null ? DEFAULT_EXPIRE_MINUTES
                : r.intValue(SettingKeys.APPROVAL_EXPIRE_MINUTES, DEFAULT_EXPIRE_MINUTES);
        return minutes <= 0 ? DEFAULT_EXPIRE_MINUTES : minutes;
    }

    /**
     * 找出这次执行里还挂着的那张待审批单（一次执行最多一张）。
     *
     * <p><b>为什么按「执行」而不是「执行 + 规则」聚合</b>（2026-12-08 放宽）：
     * 按规则聚合时，一次"改个小 bug"仍会出好几张单 —— 删临时文件是"破坏性"、
     * 起容器是"本机环境"、推分支是"出仓库"，三条规则三张单，人要连着点三次，
     * 而他要做的决定其实是同一件事："这轮改动可以落地吗"。
     * 用户的判断是"简单的问题就不要生成审批单"，于是把聚合维度收到"一次执行"。
     *
     * <p><b>危险的那张不会被顺手批掉</b>：调用方 {@code ApprovalGate} 会比对
     * 新请求的风险等级与这张单的等级，等级更高的（比如往一张"起容器"的
     * 中危单里塞一条 push）不进聚合，另开一张 —— 否则人看到"起个容器"点同意，
     * 顺手把 `git push` 也批了。
     *
     * <p><b>为什么只看 PENDING</b>：批过的单不能再往里追加命令 ——
     * 那等于让人批准过的决定覆盖了他从没看到的东西。
     *
     * <p>查库失败返回 null，让调用方照常建单：聚合是优化，不是正确性要求。
     */
    public Approval findPendingByRun(Long runId) {
        if (runId == null) {
            return null;
        }
        try {
            return approvalMapper.selectPendingByRun(runId);
        } catch (RuntimeException e) {
            log.warn("按执行查待审批单失败，退回逐条建单：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 按幂等键查已有单子（不建单）。
     *
     * <p>给"聚合"用：调用方要先知道有没有同键的待审批单，有就往里追加，
     * 没有才建新的。走 {@link #request} 是做不到这件事的 —— 它在键命中时
     * 直接返回旧单，调用方无从区分"刚建了一张"和"命中了一张旧的"。
     */
    public Approval findByDedupKey(String dedupKey) {
        if (dedupKey == null || dedupKey.isBlank()) {
            return null;
        }
        return approvalMapper.selectByDedupKey(dedupKey);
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
                expireMinutes == null || expireMinutes <= 0 ? expireMinutes() : expireMinutes));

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
        publishRequested(a);
        return a;
    }

    /**
     * 广播"有单子等人批"。
     *
     * <p><b>为什么建单要发事件</b>：实测 27 张审批单里没有一张是有人在当场处理过的 ——
     * 页面不说、微信不说，Agent 就静静停在那里等。用户的事后原话是
     * 「一个问题能有这么多审批待办 还没有提示」。
     *
     * <p>事件失败不能影响建单：这张单已经落库了，通知丢了下一次轮询还能看见。
     * 所以这里吞掉异常只记 warn，不往外抛。
     */
    private void publishRequested(Approval a) {
        if (events == null) {
            return;
        }
        try {
            events.publishEvent(new com.aihub.common.ApprovalRequestedEvent(
                    a.getId(), a.getApprovalNo(), a.getTitle(), a.getRiskLevel(),
                    a.getTaskId(), a.getTaskNo()));
        } catch (RuntimeException e) {
            log.warn("审批单 {} 的建单通知没发出去：{}", a.getApprovalNo(), e.getMessage());
        }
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
        recordAction(approvalId, actionOf(to), from, to, operator, note);
    }

    /**
     * 写一条动作流水（可指定动作名）。
     *
     * <p>为什么需要这个重载：合并同类请求时 {@code from} 与 {@code to} 都是 PENDING，
     * 按目标状态推不出来它其实是 MERGE，只能由调用方明说。
     */
    private void recordAction(Long approvalId, String action, String from, String to,
                              String operator, String note) {
        try {
            ApprovalAction act = new ApprovalAction();
            act.setApprovalId(approvalId);
            act.setAction(action);
            act.setOperator(operator == null ? ApprovalAction.OPERATOR_SYSTEM : operator);
            act.setNote(note);
            act.setFromStatus(from);
            act.setToStatus(to);
            actionMapper.insert(act);
        } catch (RuntimeException e) {
            log.warn("写审批流水失败（不影响审批结论）：{}", e.getMessage());
        }
    }

    private static String actionOf(String toStatus) {
        return switch (toStatus) {
            case Approval.STATUS_APPROVED -> ApprovalAction.ACTION_APPROVE;
            case Approval.STATUS_REJECTED -> ApprovalAction.ACTION_REJECT;
            case Approval.STATUS_EXPIRED -> ApprovalAction.ACTION_EXPIRE;
            case Approval.STATUS_CANCELLED -> ApprovalAction.ACTION_CANCEL;
            default -> "CREATE";
        };
    }

    /**
     * 把一条后续请求并进已存在的待审批单。
     *
     * <p><b>为什么要聚合</b>：一次执行里 Agent 常常连着请求同类动作 ——
     * 实测 TASK-10112 一次执行挂了六张单，全是同一件事的不同命令。
     * 人得点六次，而它们其实是一个决定。现在按"一次执行 + 一条命中规则"聚合，
     * 后续命令追加进同一张单的详情，批准一次全部放行。
     *
     * <p>只往 PENDING 的单上追加。已批过的单再改详情，等于篡改了人当时看到的东西。
     *
     * @return 追加成功返回 true；单子已不是 PENDING（被批/被驳/过期）返回 false，
     *         调用方据此决定是继续等原单还是新开一张
     */
    @Transactional
    public boolean mergeInto(Long approvalId, String command, String rule) {
        if (approvalId == null) {
            return false;
        }
        Approval a = approvalMapper.selectById(approvalId);
        if (a == null || !a.pending()) {
            return false;
        }
        StringBuilder add = new StringBuilder();
        add.append("\n--- 又一条同类请求 ---\n");
        if (rule != null && !rule.isBlank()) {
            add.append("命中规则：").append(rule.trim()).append('\n');
        }
        add.append("命令原文：\n").append(command == null ? "" : command.trim()).append('\n');

        int n = approvalMapper.appendDetail(approvalId, add.toString());
        if (n == 0) {
            return false;
        }
        recordAction(approvalId, ApprovalAction.ACTION_MERGE,
                Approval.STATUS_PENDING, Approval.STATUS_PENDING,
                ApprovalAction.OPERATOR_AGENT, "合并同类请求：" + abbreviate(command, 80));
        log.info("审批单 {} 并入一条同类请求（命中 {}）", a.getApprovalNo(), rule);
        return true;
    }

    /** 把到点的单子批量置为过期。由定时任务调用。 */    @Transactional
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
        // 首次调用时（seq 还是 -1）从库里捞一次最大值续上，之后纯内存自增。
        // 存的是**完整体单号数值**（如 10001），不是偏移量 ——
        // 这样 format 里不用再做 +10000 的补偿，少一处算错的机会。
        // 用 CAS 而不是 synchronized：只在初始化那一次有竞争，之后都是无锁自增。
        if (seq.get() < 0) {
            long max = 10000L;
            try {
                Long dbMax = approvalMapper.selectMaxNo();
                if (dbMax != null && dbMax > max) {
                    max = dbMax;
                }
            } catch (RuntimeException e) {
                // 查不到就保守按当前时间推一个够大的号，宁可断号也不能撞号
                log.warn("读取审批单号最大值失败，改用时间戳兜底：{}", e.toString());
                max = 10000L + System.currentTimeMillis() % 1_000_000_000L;
            }
            seq.compareAndSet(-1L, max);
        }
        return String.format("APR-%05d", seq.incrementAndGet());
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

    /** 单行截断，给流水里的备注用（那边不需要保留多行格式）。 */
    private static String abbreviate(String s, int n) {
        return truncate(s, n);
    }
}
