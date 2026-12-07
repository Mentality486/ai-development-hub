package com.aihub.channel.service;

import com.aihub.common.ApprovalVoter;
import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import com.aihub.system.user.UserService;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * 微信里的审批入口。
 *
 * <p><b>它补的是什么洞</b>：审批闭环在网页侧已经通了（挂起 → 等 → 批准后任务续跑），
 * 但微信里只有一条 {@code /approvals} 说"请去网页批"。而任务卡住的时候，
 * 人恰恰最可能不在电脑前 —— 审批默认 30 分钟过期，等他回到电脑前，
 * 单子已经 EXPIRED、任务已经 PAUSED。体检报告 P2-4 记的就是这个：
 * 微信是主入口，主入口里不能批。
 *
 * <p><b>为什么批准必须比查询严</b>：{@code /approvals} 只是看一眼，
 * 而批准等于放行一条被系统主动拦下的危险动作（push、改数据库、发版）。
 * 所以这里三道门：
 * <ol>
 *   <li><b>必须绑定了系统账号</b> —— 未绑定的微信身份在库里是"无归属"，
 *       让它批等于任何人拿到这个微信号就能推代码；</li>
 *   <li><b>必须有审批权限</b> —— 与网页侧同一套判据（{@code approval:decide}），
 *       不是另写一套"看起来差不多"的规则；</li>
 *   <li><b>高风险要二次确认</b> —— 手滑打错一个单号，后果是不可逆的。</li>
 * </ol>
 *
 * <p><b>为什么高风险要二次确认而不是干脆禁止</b>：禁止的话人只能去网页，
 * 又回到"不在电脑前就干等过期"。要的是"慢一点、看清楚了再点"，
 * 不是"不许点"。
 */
@Service
public class ChannelApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ChannelApprovalService.class);

    /**
     * 需要二次确认的风险等级。
     *
     * <p>只挑这两档：{@code MEDIUM} 是"会改动本机环境"，出错能重来；
     * {@code HIGH}（删掉的东西找不回来）和 {@code CRITICAL}（推代码、发版、
     * 动数据库、越过工作目录）一旦批错没有后悔药。
     */
    private static final List<String> NEED_CONFIRM = List.of("HIGH", "CRITICAL");

    private final ObjectProvider<ApprovalVoter> voterProvider;
    private final SysUserMapper userMapper;
    private final UserService userService;

    public ChannelApprovalService(ObjectProvider<ApprovalVoter> voterProvider,
                                  SysUserMapper userMapper,
                                  UserService userService) {
        this.voterProvider = voterProvider;
        this.userMapper = userMapper;
        this.userService = userService;
    }

    /**
     * 真装了审批模块才返回实现，没装返回 {@code null}。
     *
     * <p><b>为什么要区分"没装"和"没有这张单"</b>：{@link ApprovalVoter#NONE} 的
     * {@code view} 也返回 null，两者在调用处长得一模一样。而这两种情况对人的
     * 含义完全不同 —— "没有这张单"会让人以为自己记错了单号，于是反复敲；
     * 真实原因是审批模块根本没装载，敲多少次都不可能有。
     * 兜底实现只该保证"不崩、不假装成功"，不该替调用方编理由。
     */
    private ApprovalVoter voterOrNull() {
        return voterProvider == null ? null : voterProvider.getIfAvailable();
    }

    private ApprovalVoter voter() {
        ApprovalVoter v = voterOrNull();
        return v == null ? ApprovalVoter.NONE : v;
    }

    /**
     * 待处理清单。
     *
     * <p>不判权限：能看见"有几张单在等"不构成风险，而看不见才让人干等。
     * 真正的门槛在 {@link #decide}。
     */
    public String pending() {
        List<ApprovalVoter.Snapshot> items;
        try {
            items = voter().pending(5);
        } catch (RuntimeException e) {
            log.warn("查待审批单失败：{}", e.getMessage());
            return "查待审批单时出错了，稍后再试。";
        }
        if (items.isEmpty()) {
            return "现在没有等你点头的单子。";
        }
        StringBuilder sb = new StringBuilder("⏸ 有 " + items.size() + " 张单在等你点头\n");
        for (ApprovalVoter.Snapshot a : items) {
            sb.append("\n").append(a.approvalNo());
            if (a.taskNo() != null && !a.taskNo().isBlank()) {
                sb.append("  ").append(a.taskNo());
            }
            sb.append("\n  ").append(abbreviate(a.title(), 60));
            String risk = riskWord(a.riskLevel());
            if (risk != null) {
                sb.append("\n  影响面：").append(risk);
            }
            sb.append("\n");
        }
        sb.append("\n批：/approve ").append(items.get(0).approvalNo());
        sb.append("\n驳：/reject ").append(items.get(0).approvalNo()).append(" 理由");
        sb.append("\n要看完整命令，去「审批中心」页面。");
        return sb.toString();
    }

    /**
     * 批准或驳回。
     *
     * @param arg     命令后面的参数，格式 {@code APR-10001 [确认] [附言]}
     * @param approve true 批准
     * @param session 渠道会话，用来判"这个人能不能批"
     */
    public String decide(String arg, boolean approve, com.aihub.channel.entity.ChannelSession session) {
        String word = approve ? "批" : "驳";
        if (arg == null || arg.isBlank()) {
            return "要" + word + "哪张单？格式：/" + (approve ? "approve" : "reject")
                    + " APR-10001" + (approve ? "" : " 理由") + "\n发 /approvals 看待处理的单号。";
        }
        String[] parts = arg.trim().split("\\s+", 3);
        String no = parts[0].toUpperCase(java.util.Locale.ROOT);
        if (!no.startsWith("APR-")) {
            // 人常只记得数字，补上前缀比让他重敲一次省事
            no = "APR-" + no.replaceFirst("^#", "");
        }

        // ---- 第零道门：审批模块得真的在 ----
        // 放在最前面，因为后面每条失败都会把人往具体方向指（去绑定、去要权限、
        // 单号打错了）。模块没装载时那些指引全是错的，人照着做一遍也仍然不行。
        if (voterOrNull() == null) {
            log.warn("收到 /approve|/reject，但容器里没有 ApprovalVoter 实现");
            return "审批功能当前不可用（审批模块没有装载），现在没法在微信里" + word + "。\n"
                    + "这张单还在等，去「审批中心」页面能处理。";
        }

        // ---- 第一道门：必须绑定了系统账号 ----
        Long userId = session == null ? null : session.getUserId();
        if (userId == null) {
            // 说清"为什么不行"和"怎么才行"。只回一句"无权限"会让人反复试。
            return "这个微信号还没绑定系统账号，我不能替你" + word + "。\n"
                    + "危险动作的审批必须能追到具体的人 —— 找管理员在「用户与角色」里"
                    + "把你的微信绑到账号上，之后就能在微信里批了。";
        }
        SysUser me;
        try {
            me = userMapper.selectById(userId);
        } catch (RuntimeException e) {
            log.warn("查用户 {} 失败：{}", userId, e.getMessage());
            return "查你的账号信息时出错了，稍后再试。";
        }
        if (me == null) {
            return "你的微信绑到了一个不存在的账号（id=" + userId + "），请让管理员重新绑定。";
        }
        String operator = me.getUsername();

        // ---- 第二道门：与网页侧同一套权限判据 ----
        boolean allowed;
        try {
            allowed = userService.hasPermission(userId, "approval:decide");
        } catch (RuntimeException e) {
            // 查不到权限就当作没有 —— 这个判断只会被用来放行危险动作，
            // 取不到数据时宁可让人去网页批，也不能因为一次库抖动放行。
            log.warn("判用户 {} 的审批权限失败，按无权限处理：{}", userId, e.getMessage());
            allowed = false;
        }
        if (!allowed) {
            return "你没有审批权限（需要「approval:decide」），不能替系统放行这类动作。\n"
                    + "找团队长或管理员处理，或者去「审批中心」看你为什么没有这个权限。";
        }

        // ---- 取快照：既为二次确认判风险，也为在失败时说清是哪张单 ----
        ApprovalVoter.Snapshot snap;
        try {
            snap = voter().view(no);
        } catch (RuntimeException e) {
            log.warn("查审批单 {} 失败：{}", no, e.getMessage());
            snap = null;
        }
        if (snap == null) {
            return "没有 " + no + " 这张审批单。发 /approvals 看待处理的单号。";
        }

        // ---- 第三道门：高风险要二次确认 ----
        boolean confirmed = parts.length > 1
                && ("确认".equals(parts[1]) || "confirm".equalsIgnoreCase(parts[1]));
        if (approve && NEED_CONFIRM.contains(snap.riskLevel()) && !confirmed) {
            StringBuilder sb = new StringBuilder();
            sb.append("这张单影响面比较大，要你再确认一次：\n\n");
            sb.append(snap.approvalNo());
            if (snap.taskNo() != null && !snap.taskNo().isBlank()) {
                sb.append("  ").append(snap.taskNo());
            }
            sb.append("\n  ").append(abbreviate(snap.title(), 80));
            String risk = riskWord(snap.riskLevel());
            if (risk != null) {
                sb.append("\n  影响面：").append(risk);
            }
            if (snap.matchedRule() != null && !snap.matchedRule().isBlank()) {
                sb.append("\n  触发规则：").append(abbreviate(snap.matchedRule(), 80));
            }
            sb.append("\n\n确认要批，请再发一次带上「确认」：\n");
            sb.append("/approve ").append(snap.approvalNo()).append(" 确认");
            return sb.toString();
        }

        // 附言：批准时第二段可能是"确认"，也可能是想说的话；驳回时第二段起就是理由
        String note = approve
                ? (parts.length > 2 ? parts[2] : null)
                : (parts.length > 1 ? String.join(" ", java.util.Arrays.copyOfRange(parts, 1, parts.length)) : null);

        String err = voter().decide(no, approve, operator, note == null ? null : abbreviate(note, 200));
        if (err != null) {
            return err;
        }
        if (approve) {
            return "已批准 " + no + "。Agent 会接着往下做，完成后我把结果发给你。";
        }
        return "已驳回 " + no + "。任务会停下，不会自己重试 —— 要再试需要重新发起。";
    }

    /**
     * 风险等级翻译成"会影响到什么"。
     *
     * <p>与 {@code ApprovalNotifier.riskWord} 同一套措辞：同一个人在两处看到
     * 同一张单，说法必须一致，否则他会怀疑是不是两张不同的单。
     */
    private static String riskWord(String level) {
        if (level == null) {
            return null;
        }
        return switch (level) {
            case "LOW" -> "只动当前工作区，能回滚";
            case "MEDIUM" -> "会改动本机环境（容器、服务、端口）";
            case "HIGH" -> "删掉的东西找不回来";
            case "CRITICAL" -> "会影响到本机之外（推代码、发版、动数据库、越过工作目录）";
            default -> null;
        };
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
