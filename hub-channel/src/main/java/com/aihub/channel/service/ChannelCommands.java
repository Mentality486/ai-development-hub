package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.common.BusinessException;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.service.TaskService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 微信里的斜杠命令。
 *
 * <p><b>为什么单独一个类</b>：这六条命令原来全都没实现 —— 体检报告 S2。
 * {@code CommandService.detect} 对任何以 {@code /} 开头的输入都只返回
 * {@code QUERY("斜杠命令")}，然后 {@code ChannelTaskRouter} 一律走
 * {@code answerQuery}，于是 {@code /help}、{@code /agents}、{@code /projects}、
 * {@code /status}、{@code /cancel TASK-10020} 五条返回的内容<b>一字不差</b>。
 * 需求文档第七节明确列了这六条命令，用户按文档敲下去却得到同一段任务概况 ——
 * 这比没有命令更糟：用户会以为是命令没生效，反复试。
 *
 * <p><b>为什么命令解析不交给模型</b>：斜杠命令的价值就在于确定性。
 * 用户敲 {@code /cancel TASK-10001}，要的是"取消了"或"没取消，因为 X"，
 * 而不是一段"看起来像取消了"的话。取消是不可逆动作，交给模型复述必失真。
 *
 * <p><b>为什么不放在 ChannelTaskRouter 里</b>：路由器已经 700 行，
 * 管的是"这句话该走哪一档"；命令是"这一档里具体做什么"。
 * 混在一起的后果是加一条命令就要通读整个分流逻辑。
 */
@Service
public class ChannelCommands {

    private static final Logger log = LoggerFactory.getLogger(ChannelCommands.class);

    /** 命令处理结果。{@code handled=false} 表示这不是一条认识的命令。 */
    public record Result(boolean handled, String reply) {

        static Result of(boolean handled, String reply) {
            return new Result(handled, reply);
        }
    }

    private final TaskService taskService;
    private final HubProjectMapper projectMapper;
    private final com.aihub.agent.mapper.AgentRegistryMapper agentMapper;

    /**
     * 审批入口，可空。
     *
     * <p><b>为什么要留一个空实现的可能</b>：{@code ChannelCommands} 在好几个用例里
     * 是直接 new 的（四参构造），而审批入口依赖 {@code ApprovalVoter} 这个
     * 由 hub-approval 提供的可选 bean。为了一条命令让所有用例都去造一个假的
     * 审批模块不值得；没有它时 {@code /approvals} 退回原来那句"去网页批"。
     */
    private final ChannelApprovalService approvalService;

    /**
     * 用户表，只用来看 {@code team_lead}。
     *
     * <p>与 {@code ChannelTaskRouter} 同样的取舍：hub-channel 依赖 hub-system，
     * 直接用它的 mapper 比多绕一层服务类少一个耦合点。
     */
    private final com.aihub.system.mapper.SysUserMapper userMapper;

    public ChannelCommands(TaskService taskService,
                           HubProjectMapper projectMapper,
                           com.aihub.agent.mapper.AgentRegistryMapper agentMapper,
                           com.aihub.system.mapper.SysUserMapper userMapper) {
        this(taskService, projectMapper, agentMapper, userMapper, null);
    }

    /**
     * Spring 用的那个。
     *
     * <p><b>这个 {@code @Autowired} 不能省</b>：两个构造器并存时 Spring 无法选择，
     * 会报 {@code No default constructor found} 让应用起不来 ——
     * {@code ApprovalService} 那边踩过一次，这里记下来。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ChannelCommands(TaskService taskService,
                           HubProjectMapper projectMapper,
                           com.aihub.agent.mapper.AgentRegistryMapper agentMapper,
                           com.aihub.system.mapper.SysUserMapper userMapper,
                           ChannelApprovalService approvalService) {
        this.taskService = taskService;
        this.projectMapper = projectMapper;
        this.agentMapper = agentMapper;
        this.userMapper = userMapper;
        this.approvalService = approvalService;
    }

    /**
     * 认一条命令并执行。
     *
     * @param text    用户原话（已含斜杠）
     * @param session 渠道会话，用来判"这个人能看什么"
     */
    public Result handle(String text, ChannelSession session) {
        if (text == null) {
            return Result.of(false, null);
        }
        String t = text.trim();
        if (!t.startsWith("/")) {
            return Result.of(false, null);
        }
        // 命令名与参数分开：/cancel TASK-10001 的 TASK-10001 是参数，
        // /help 没有参数。用空白切一次就够，参数里不会再有空白。
        String[] parts = t.substring(1).trim().split("\\s+", 2);
        String cmd = parts.length == 0 ? "" : parts[0].toLowerCase(java.util.Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].trim() : "";

        Long userId = session == null ? null : session.getUserId();
        boolean viewAll = viewAll(session);

        return switch (cmd) {
            case "help", "?" -> Result.of(true, help());
            case "agents" -> Result.of(true, agents(session));
            case "status" -> Result.of(true, status(session, userId, viewAll));
            case "tasks" -> Result.of(true, tasks(session, userId, viewAll));
            case "projects" -> Result.of(true, projects(session));
            case "cancel" -> Result.of(true, cancel(arg, userId, viewAll));
            case "approvals", "approval" -> Result.of(true, approvals());
            case "approve" -> Result.of(true, decide(arg, true, session));
            case "reject" -> Result.of(true, decide(arg, false, session));
            default -> Result.of(true, unknown(cmd));
        };
    }

    /**
     * 不认识的命令要明确说不认识并给出清单。
     *
     * <p>不能返回 {@code handled=false} 让它掉回聊天档：那样用户敲
     * {@code /hlp}（打错字）会得到一段模型生成的自然语言回答，
     * 看上去"命令生效了"，实际什么都没做。打错字必须看得见。
     */
    private String unknown(String cmd) {
        return "没有 /" + cmd + " 这条命令。发 /help 看可用命令。";
    }

    private String help() {
        return """
                可用命令：
                /help            这份清单
                /agents          执行 Agent 的在线状态与并发占用
                /status          任务概况（按你能看到的范围统计）
                /tasks           最近的任务清单
                /projects        你能用的项目
                /cancel TASK-10001   取消一个任务
                /approvals       有哪些单在等你点头
                /approve APR-10001   批准（高风险的加「确认」）
                /reject APR-10001 理由   驳回

                不带斜杠直接说话也行 —— 我会按意思判断是聊天、查进度还是派活。""";
    }

    /**
     * Agent 状态。
     *
     * <p>状态词用中文：数据库里是 {@code ONLINE}，用户看不懂；
     * 但也不能直接翻译成"在线/离线"就完事 —— "忙碌"和"离线"对用户的含义完全不同
     * （一个等一会儿就好，一个得去修）。所以照 {@code AgentStatus.label} 的九档来。
     */
    private String agents(ChannelSession session) {
        List<com.aihub.agent.entity.AgentRegistry> all;
        try {
            all = agentMapper.selectAll();
        } catch (RuntimeException e) {
            log.warn("读取 Agent 清单失败：{}", e.getMessage());
            return "读不到 Agent 清单（数据库异常），现在没法回答。";
        }
        if (all == null || all.isEmpty()) {
            return "还没有登记任何 Agent。";
        }
        StringBuilder sb = new StringBuilder("执行 Agent：\n");
        int usable = 0;
        for (com.aihub.agent.entity.AgentRegistry a : all) {
            String status = a.getStatus();
            String label = com.aihub.agent.entity.AgentStatus.label(status);
            boolean on = com.aihub.agent.entity.AgentStatus.dispatchable(status)
                    && !Boolean.FALSE.equals(a.getEnabled());
            if (on) {
                usable++;
            }
            sb.append("· ").append(name(a)).append(" — ").append(label);
            if (!Boolean.FALSE.equals(a.getEnabled())) {
                sb.append("，占用 ").append(a.getCurrentSessions() == null ? 0 : a.getCurrentSessions())
                        .append("/").append(a.getMaxConcurrency() == null ? 0 : a.getMaxConcurrency());
            } else {
                sb.append("（已停用）");
            }
            if (a.getVersion() != null && !a.getVersion().isBlank()) {
                sb.append("，v").append(a.getVersion());
            }
            // 异常才提错误。正常状态挂一串历史错误只会让人以为现在还坏着。
            if (com.aihub.agent.entity.AgentStatus.ERROR.equals(status)
                    && a.getLastError() != null && !a.getLastError().isBlank()) {
                sb.append("\n  最近错误：").append(abbreviate(a.getLastError(), 100));
            }
            sb.append("\n");
        }
        sb.append("\n现在能接活的有 ").append(usable).append(" 个。");
        if (usable == 0) {
            sb.append("派活会被拒绝 —— 得先让至少一个 Agent 上线。");
        }
        return sb.toString();
    }

    /**
     * 任务概况。
     *
     * <p><b>数字必须按可见范围算</b>：体检报告 S3 —— 原来这里拿全团队的数字，
     * 用户问"我的活怎么样了"得到的是"系统共 19 个任务"。
     * 数字本身没错，但答的不是他问的问题，而且顺带泄露了别人的任务量。
     */
    private String status(ChannelSession session, Long userId, boolean viewAll) {
        Map<String, Object> summary;
        try {
            summary = taskService.summaryForViewer(userId, viewAll);
        } catch (RuntimeException e) {
            log.warn("读取任务概况失败：{}", e.getMessage());
            return "读不到任务概况（数据库异常），现在没法回答。";
        }
        @SuppressWarnings("unchecked")
        Map<String, Integer> byStatus = (Map<String, Integer>) summary.get("byStatus");

        StringBuilder sb = new StringBuilder();
        String scope = scopeWord(session, viewAll);
        sb.append(scope).append("共 ").append(summary.get("total")).append(" 个")
                .append("，执行中 ").append(summary.get("running"))
                .append("，今日新增 ").append(summary.get("today")).append("。\n");

        boolean any = false;
        StringBuilder counts = new StringBuilder();
        for (String st : new String[]{TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.VERIFYING,
                TaskStatus.SUCCESS, TaskStatus.FAILED, TaskStatus.CANCELLED}) {
            Integer v = byStatus == null ? null : byStatus.get(st);
            if (v != null && v > 0) {
                counts.append(TaskStatus.label(st)).append(" ").append(v).append("  ");
                any = true;
            }
        }
        if (any) {
            sb.append(counts.toString().trim()).append("\n");
        }
        return sb.toString().trim();
    }

    private String tasks(ChannelSession session, Long userId, boolean viewAll) {
        List<HubTask> recent;
        try {
            recent = taskService.listForViewer(null, 8, userId, viewAll);
        } catch (RuntimeException e) {
            log.warn("读取任务清单失败：{}", e.getMessage());
            return "读不到任务清单（数据库异常），现在没法回答。";
        }
        if (recent == null || recent.isEmpty()) {
            return scopeWord(session, viewAll) + "还没有任何任务。";
        }
        StringBuilder sb = new StringBuilder(scopeWord(session, viewAll)).append("最近 ")
                .append(recent.size()).append(" 个任务：\n");
        for (HubTask t : recent) {
            sb.append("· ").append(t.getTaskNo()).append(" ")
                    .append(TaskStatus.label(TaskStatus.normalize(t.getStatus())))
                    .append(" — ").append(abbreviate(t.getTitle(), 30));
            if (TaskStatus.FAILED.equals(TaskStatus.normalize(t.getStatus()))
                    && t.getErrorMessage() != null && !t.getErrorMessage().isBlank()) {
                sb.append("\n  原因：").append(abbreviate(t.getErrorMessage(), 60));
            }
            sb.append("\n");
        }
        sb.append("\n看某个任务的详情，直接问我「TASK-xxxx 怎么样了」。");
        return sb.toString();
    }

    private String projects(ChannelSession session) {
        List<HubProject> mine = visible(session);
        if (mine.isEmpty()) {
            return "你名下现在没有可用的项目。需要的话让团队长在「项目中心」指给你，"
                    + "或者注册一个你自己的项目。";
        }
        StringBuilder sb = new StringBuilder("你能用的项目：\n");
        for (HubProject p : mine) {
            sb.append("· ").append(safe(p.getName(), p.getProjectNo()))
                    .append(" — ").append(safe(p.getLocalPath(), "未设置路径"));
            if (p.getId() != null && p.getId().equals(session == null ? null : session.getProjectId())) {
                sb.append("（这段对话现在锚在它上面）");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 取消任务。
     *
     * <p><b>必须先判归属再动手</b>：{@code taskService.cancel} 只认任务号，
     * 任何白名单用户敲 {@code /cancel TASK-10001} 都能取消别人的任务。
     * 权限判在命令这一侧，因为 cancel 本身是 hub-task 的通用能力
     * （Web 端有自己的 {@code requireVisible}），两边口径必须一致但入口不同。
     */
    private String cancel(String arg, Long userId, boolean viewAll) {
        if (arg == null || arg.isBlank()) {
            return "要取消哪个任务？格式：/cancel TASK-10001";
        }
        String no = arg.trim().toUpperCase(java.util.Locale.ROOT);
        if (!no.startsWith("TASK-")) {
            no = "TASK-" + no.replaceFirst("^#", "");
        }
        try {
            if (!taskService.canOperate(no, userId, viewAll)) {
                // 不区分"不存在"和"不归你"以外的细节，但要说清是权限而不是打错了字 ——
                // 让人反复换写法找任务号，比直接说"不归你管"更耗人。
                HubTask exist = null;
                try {
                    exist = taskService.getByNo(no);
                } catch (RuntimeException ignore) {
                    // 查不到就是真不存在，下面统一回
                }
                if (exist == null) {
                    return "没有 " + no + " 这个任务。发 /tasks 看你的任务号。";
                }
                return no + " 不归你管，我不能替你取消。";
            }
            HubTask t = taskService.cancel(no);
            return "已取消 " + t.getTaskNo() + "（" + abbreviate(t.getTitle(), 30) + "）。"
                    + "\n如需重做，跟我说一声，我新建一个。";
        } catch (BusinessException e) {
            // 已是终态等情况：BusinessException 的 message 是给人看的，直接透传
            return e.getMessage();
        } catch (RuntimeException e) {
            log.warn("取消任务 {} 失败：{}", no, e.getMessage());
            return "取消 " + no + " 失败了：" + e.getMessage();
        }
    }

    /**
     * 待办审批。
     *
     * <p>需求里没把 {@code /approvals} 列进那六条命令，但体检报告 S7 记着
     * "微信侧没有任何审批入口，审批单建出来就必然烂在库里"。至少要让用户
     * 知道有东西在等他批、并且能去哪里批 —— 光靠 Web 后台的角标不够，
     * 因为用户的主入口是微信。
     */
    private String approvals() {
        if (approvalService == null) {
            // 没有装载审批入口（比如独立运行 hub-channel 的测试）
            return "审批在 Web 管理后台的「审批中心」处理（微信里暂不能直接批 —— "
                    + "审批是不可逆动作，需要看到完整的命令与风险等级）。\n"
                    + "如果一直等不到你去批，单据会在配置的有效期后自动过期，任务那一步算没做成。";
        }
        return approvalService.pending();
    }

    /**
     * {@code /approve} 与 {@code /reject}。
     *
     * <p>没有独立成两个方法是因为两条路只差一个布尔值，而所有的判断
     * （绑定、权限、二次确认）完全一样 —— 分成两份迟早会改漏一处，
     * 而漏掉的那一处通常是更危险的那条（批准）。
     */
    private String decide(String arg, boolean approve, ChannelSession session) {
        if (approvalService == null) {
            return "微信里暂时不能" + (approve ? "批准" : "驳回")
                    + "审批单，请到 Web 管理后台的「审批中心」处理。";
        }
        return approvalService.decide(arg, approve, session);
    }

    // ---------------- 可见性（与 ChannelTaskRouter 同口径） ----------------

    /**
     * 是否看全量。
     *
     * <p>与 {@code ChannelTaskRouter.visibleProjects} 同源：没绑账号只算"无归属"，
     * 绑了账号看 {@code team_lead}。两处判据必须一致，否则会出现
     * "命令里看不到、直接问却能看见"。
     */
    private boolean viewAll(ChannelSession session) {
        Long userId = session == null ? null : session.getUserId();
        if (userId == null) {
            return false;
        }
        try {
            com.aihub.system.entity.SysUser u = userMapper.selectById(userId);
            return u != null && Boolean.TRUE.equals(u.getTeamLead());
        } catch (RuntimeException e) {
            log.warn("判断用户 {} 是否团队长失败，按普通成员处理：{}", userId, e.getMessage());
            return false;
        }
    }

    private List<HubProject> visible(ChannelSession session) {
        Long userId = session == null ? null : session.getUserId();
        try {
            if (userId == null) {
                return projectMapper.selectActive().stream()
                        .filter(p -> p.getOwnerUserId() == null)
                        .toList();
            }
            if (viewAll(session)) {
                return projectMapper.selectActive();
            }
            return projectMapper.selectActiveForUser(userId);
        } catch (RuntimeException e) {
            log.warn("读取可用项目失败：{}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private String scopeWord(ChannelSession session, boolean viewAll) {
        if (session == null || session.getUserId() == null) {
            return "（未绑定账号，只看得到归属前）任务";
        }
        return viewAll ? "全团队任务：" : "你的任务：";
    }

    private static String name(com.aihub.agent.entity.AgentRegistry a) {
        return a.getDisplayName() == null || a.getDisplayName().isBlank()
                ? a.getAgentKey() : a.getDisplayName();
    }

    private static String safe(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
