package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.common.BusinessException;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.system.llm.CommandService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.service.TaskDispatcher;
import com.aihub.task.service.TaskService;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 微信一句话 → 判定意图 → 该干活就建任务，该聊天就聊天。
 *
 * <p><b>这个类是整条闭环缺的那一节</b>。之前 {@code WeChatInboundService} 拿到消息后
 * 只有一条路：{@code commandService.chatOnce} —— 不管用户说"帮我改个 bug"还是"你好"，
 * 都只是回一段话。{@link CommandService#detect} 早就写好了（带完整的意图判定规则），
 * 但全仓只有一个"意图预览"接口在调它，判完什么也不做。于是微信那头永远只在聊天，
 * 任务中心永远是空的。
 *
 * <p><b>三档分流的依据</b>：
 * <ul>
 *   <li>{@code QUERY} —— 查任务、查 Agent。**用真实数据回答，不交给模型**。
 *       让模型复述任务状态，它会编；库里明明有，就该直接查出来说。</li>
 *   <li>{@code CREATE_TASK} —— 建任务、开 worktree、派给 Agent、立即入队。</li>
 *   <li>{@code CHAT} —— 交给总指挥对话。</li>
 * </ul>
 *
 * <p><b>为什么建任务要开 worktree 而不是直接用项目目录</b>：Agent 会在工作目录里
 * 真实改文件。直接在 {@code mgiot-pms} 这种真实仓库上跑，等于让 Agent 对着还没提交的
 * 工作区动手，出了问题分不清哪行是谁改的。每个任务一个独立副本是需求里写死的前提。
 */
@Service
public class ChannelTaskRouter {

    private static final Logger log = LoggerFactory.getLogger(ChannelTaskRouter.class);

    private final CommandService commandService;
    private final TaskService taskService;
    private final TaskDispatcher dispatcher;
    private final WorktreeService worktreeService;
    private final HubProjectMapper projectMapper;
    private final com.aihub.agent.mapper.AgentRegistryMapper agentMapper;

    /**
     * 会话表。
     *
     * <p>路由要用它把"这段对话说的是哪个项目"记下来 —— 这是会话级项目绑定的落点。
     * 只做一件事：{@code bindProject}。不在这里读会话，会话由调用方持有，
     * 避免两处各读一次拿到不同版本。
     */
    private final com.aihub.channel.mapper.ChannelSessionMapper sessionMapper;

    /**
     * 用户表。
     *
     * <p>只用来看一个字段：{@code team_lead}。团队长能用全部项目，
     * 普通成员只能用自己负责的与公共的。
     */
    private final com.aihub.system.mapper.SysUserMapper userMapper;

    /**
     * 斜杠命令表。
     *
     * <p>单独一个类，理由见 {@link ChannelCommands} 的类注释。
     * 放在路由器里持有而不是在 WeChatInboundService 里判：
     * 分流本来就是这个类的职责，命令是分流的第一种情况。
     */
    private final ChannelCommands commands;

    /**
     * 默认项目编号（{@code hub_project.project_no}）。
     *
     * <p>仅在"会话还没锚定项目、这句话里也没提项目、且确实只有一个 ACTIVE 项目"时
     * 用于兜底。多项目时不再拿它硬顶 —— 见 {@link #resolveProject} 的注释。
     */
    @Value("${hub.channel.default-project-no:}")
    private String defaultProjectNo;

    @org.springframework.beans.factory.annotation.Autowired
    public ChannelTaskRouter(CommandService commandService,
                             TaskService taskService,
                             TaskDispatcher dispatcher,
                             WorktreeService worktreeService,
                             HubProjectMapper projectMapper,
                             com.aihub.agent.mapper.AgentRegistryMapper agentMapper,
                             com.aihub.channel.mapper.ChannelSessionMapper sessionMapper,
                             com.aihub.system.mapper.SysUserMapper userMapper,
                             ChannelCommands commands) {
        this.commandService = commandService;
        this.taskService = taskService;
        this.dispatcher = dispatcher;
        this.worktreeService = worktreeService;
        this.projectMapper = projectMapper;
        this.agentMapper = agentMapper;
        this.sessionMapper = sessionMapper;
        this.userMapper = userMapper;
        this.commands = commands;
    }

    /**
     * 不带命令表的构造器，保留给既有单测。
     *
     * <p>斜杠命令走 {@code null} 时降级为"不认识命令"，掉回原来的 detect 分支 ——
     * 老用例测的都是自然语言分流，不该因为新增命令表而全部改构造。
     * 生产环境由 Spring 注入 9 参构造器。
     */
    public ChannelTaskRouter(CommandService commandService,
                             TaskService taskService,
                             TaskDispatcher dispatcher,
                             WorktreeService worktreeService,
                             HubProjectMapper projectMapper,
                             com.aihub.agent.mapper.AgentRegistryMapper agentMapper,
                             com.aihub.channel.mapper.ChannelSessionMapper sessionMapper,
                             com.aihub.system.mapper.SysUserMapper userMapper) {
        this(commandService, taskService, dispatcher, worktreeService, projectMapper,
                agentMapper, sessionMapper, userMapper, null);
    }

    /**
     * 分流结果。
     *
     * @param kind   走的是哪一档
     * @param reply  立刻回给用户的话（任务类是一句"接下来会怎样"，不是最终结果）
     * @param taskNo 建了任务时的任务号，没建为 null
     * @param projectId 这段对话当前锚定的项目，可空。
     *                  聊天与查询也要带出去 —— 让总指挥知道"我们现在说的是哪个项目"，
     *                  否则它介绍项目时只能用提示词里的通用清单，说不出"就是你刚说的那个"。
     */
    public record Routed(Kind kind, String reply, String taskNo, Long projectId) {

        /** 不关心项目上下文的档位用这个。 */
        public Routed(Kind kind, String reply, String taskNo) {
            this(kind, reply, taskNo, null);
        }
    }

    public enum Kind { CHAT, QUERY, TASK }

    /**
     * 判定并执行。
     *
     * @param session 渠道会话，任务会挂到这个会话上 —— 这是任务结束后能找到
     *                "该回报给谁"的唯一线索，必须在建任务时就写进 conversation_id。
     */
    public Routed route(ChannelSession session, String text) {
        // 斜杠命令先走命令表。必须在 detect 之前 —— detect 对任何 "/" 开头的输入
        // 都只回一句 QUERY("斜杠命令")，判完就不管了，于是 /help /agents /projects
        // /status /cancel 全部落到同一个 answerQuery，返回一字不差的一段话。
        // 体检报告 S2 记的就是这条：六条命令五条假。命令解析要确定性，不能交给模型。
        if (text != null && text.trim().startsWith("/") && commands != null) {
            ChannelCommands.Result cr = commands.handle(text, session);
            if (cr.handled()) {
                return new Routed(Kind.QUERY, cr.reply(), null,
                        session == null ? null : session.getProjectId());
            }
        }
        // 用 detectSmart 而不是 detect：detect 是纯关键词表，体检实测（S6）
        // 把「为什么编译不过」判成派活（白开 worktree、白跑一次编译），
        // 又把「看看 pms 最近有什么改动」判成闲聊（用户以为派下去了，其实什么也没做）。
        // detectSmart 只在规则真的犹豫时才问一次模型，明确命令仍走规则，不多花一分钱。
        CommandService.IntentResult intent = commandService.detectSmart(text);
        if (intent == null) {
            // 兜底：intent 判不出来（复核链路异常返回 null）就退回纯规则。
            // 分流是主链路，判不出来要让用户至少还能对话，不能把消息卡在这儿。
            intent = commandService.detect(text);
        }
        log.info("微信意图判定：{}（{}），会话={}", intent.intent(), intent.reason(),
                session == null ? "(无会话)" : session.getSessionKey());

        // 先说到的项目先认领。
        // 这一步刻意放在分流之前：用户说"你知道 mgiot-pms 项目吗，给我介绍一下"
        // 走的是聊天档，但这句话本身就说明"这段对话在聊 mgiot-pms" ——
        // 把它绑上，下一句"那它的登录模块在哪"就不用再重复项目名。
        // 绑不上（没提项目、或提到的不在册）就保持原样，不猜。
        Long mentioned = bindIfMentioned(session, text);

        return switch (intent.intent()) {
            case CREATE_TASK -> createTask(session, text);
            case QUERY -> {
                // detect 只给一个 QUERY，不带"查什么"的信息量。
                // 这里把文本传下去，命令表已经不认识了才走到这儿。
                yield new Routed(Kind.QUERY, answerQuery(text, session), null, orSession(mentioned, session));
            }
            // UNKNOWN 也按聊天处理：判不出来不该冷场
            default -> new Routed(Kind.CHAT, null, null, orSession(mentioned, session));
        };
    }

    /** 这句话认出的项目优先，否则用会话已锚定的。 */
    private static Long orSession(Long mentioned, ChannelSession session) {
        return mentioned != null ? mentioned : (session == null ? null : session.getProjectId());
    }

    /**
     * 这句话点到了某个在册项目，就把会话锚上去，并返回它的 id。
     *
     * <p>与 {@link #bindProjectIfNeeded} 的区别：这个在分流**之前**跑，
     * 覆盖聊天与查询档；那个只在建任务成功时兜底。两处都调是有意的 ——
     * 用户可能先问"介绍一下 mgiot-pms"（这里绑），也可能直接下命令（那边绑）。
     *
     * @return 认识的项目 id；没提到或不在册时返回 null（此时不清空已有锚点）
     */
    private Long bindIfMentioned(ChannelSession session, String text) {
        if (session == null || text == null || text.isBlank()) {
            return null;
        }
        List<HubProject> active = visibleProjects(session);
        HubProject p = matchByName(active, text);
        if (p == null) {
            return null;
        }
        bindProjectIfNeeded(session, p);
        return p.getId();
    }

    /**
     * 只认项目、不做任何分流判断。给"带图消息"这类不派活的入口用。
     *
     * <p>带图时 Agent 那边没法干活（ACP 只收文本），所以不走 {@link #route}，
     * 但项目还是得认 —— 用户发张截图说"pms 里这个报错怎么修"，
     * 认出项目后记下来，下一条纯文字就能直接派活。
     *
     * @return 这句话认出的项目 id；没提或不在册返回 null
     */
    public Long mentionProject(ChannelSession session, String text) {
        Long mentioned = bindIfMentioned(session, text);
        if (mentioned != null) {
            return mentioned;
        }
        return session == null ? null : session.getProjectId();
    }

    /**
     * 建任务并立即推进。
     *
     * <p><b>为什么要等事务提交后再 dispatch</b>：本方法被 {@code WeChatInboundService}
     * 的 {@code @Transactional} 方法调用，此时任务行还没提交。调度器在另一个线程、
     * 另一个连接上 {@code selectById}，读不到未提交的行，会静默空转一轮
     * （好在 5 秒轮询会兜住，但那意味着用户多等 5 秒，而且日志里看不出原因）。
     * 所以显式挂到事务提交之后，让"建任务"和"开始执行"的先后关系由代码保证，
     * 而不是靠时间差碰运气。
     */
    private Routed createTask(ChannelSession session, String text) {
        // 先看这句话有没有点名"在册但不归这个人管"的项目。
        // 必须排在 resolveProject 之前 —— 后面那条"只有一个可见项目就直接用"
        // 的兜底会把它盖过去：用户说"在能耗平台里改登录"，而他名下只有 PMS，
        // 于是任务会开在 PMS 的仓库里。这比拒绝危险得多，而测试正是抓住它的地方。
        HubProject invisible = matchInvisible(session, text);
        if (invisible != null) {
            return refuseForeignProject(session, invisible);
        }
        HubProject project = resolveProject(session, text);
        if (project == null) {
            return askWhichProject(session);
        }
        // 这句话点名了项目，就把会话锚上去：下一句"再改一下"不用重复项目名。
        // 只有"从别处认出来的"才绑（见 resolveProject 的 matched 标记），
        // 避免"没提项目但只有一个项目"时把会话误绑。
        bindProjectIfNeeded(session, project);

        // 任务号要先进 worktree 目录名与分支名，所以先占一个临时号再校正。
        // 这里用会话 id + 时间戳而不是正式任务号：正式号是插库后才回填的，
        // 而 worktree 必须在插入任务之前就准备好（TaskService 创建时就校验目录存在）。
        String slug = "wx-" + session.getId() + "-" + System.currentTimeMillis();

        WorktreeService.WorktreeResult wt;
        try {
            wt = worktreeService.create(project.getLocalPath(), slug, project.getDefaultBranch(), true);
        } catch (BusinessException e) {
            log.warn("为微信任务创建 worktree 失败：{}", e.getMessage());
            return new Routed(Kind.QUERY,
                    "要干活，但准备独立工作区失败了：" + e.getMessage()
                            + "\n（项目：" + project.getName() + " → " + project.getLocalPath() + "）", null);
        }

        HubTask task;
        try {
            task = taskService.create(new TaskService.CreateRequest(
                    null,
                    text,
                    null,
                    null,
                    null,
                    wt.path(),
                    project.getId(),
                    // 发起人：会话上记着这条微信绑的系统账号。
                    // 不传的话任务表里 user_id 永远为空，事后既查不出是谁派的活，
                    // 也没法在任务列表里按人过滤。
                    session == null ? null : session.getUserId(),
                    // requestId 用 worktree 名：同一条微信消息被重投时，
                    // WeChatInboundService 已经按 externalMsgId 去重过，
                    // 这里再兜一层，避免并发下建出两个任务。
                    slug,
                    session.getId(),
                    // 建 worktree 那一刻就知道真实分支名，直接告诉任务，
                    // 别让它再按任务号猜一个仓库里不存在的分支出来。
                    wt.branch()));
        } catch (BusinessException e) {
            log.warn("微信任务创建失败：{}", e.getMessage());
            discardWorktree(project, slug);
            // 「这句话刚派过一次」不是故障，是把话说清楚的场合：
            // 直接把已有的任务号告诉用户，他会去看那一个，而不是再催一遍。
            if (e.getMessage() != null && e.getMessage().contains("已经派过一次")) {
                return new Routed(Kind.QUERY, e.getMessage(), null);
            }
            return new Routed(Kind.QUERY, "建任务失败：" + e.getMessage(), null);
        }

        // 没有可调度 Agent 时 TaskService 会直接把任务判 FAILED，并写明原因。
        // 这种情况不能跟用户说"已派发"，得如实说没干。
        if (TaskStatus.FAILED.equals(task.getStatus())) {
            return new Routed(Kind.TASK,
                    "任务 " + task.getTaskNo() + " 没能派出去。\n"
                            + safe(task.getDispatchReason(), safe(task.getErrorMessage(), "没有可用的 Agent")),
                    task.getTaskNo());
        }

        scheduleDispatchAfterCommit(task);

        String reply = "收到，已拆成 " + stepWord(task)
                + "，交给 " + agentName(task) + " 执行。\n"
                + "任务号 " + task.getTaskNo() + "，完成后我把结果发给你。";
        return new Routed(Kind.TASK, reply, task.getTaskNo());
    }

    /**
     * 任务没建成就把刚建出来的工作区收掉。
     *
     * <p><b>为什么必须在这里做</b>：{@link WorktreeService#create} 跑在
     * {@code taskService.create} <b>之前</b>（正式任务号要插库后才回填，
     * 而建目录必须先知道目录名）。一旦建任务抛异常 —— 比如重复建单被拦、
     * 队列满了、项目没权限 —— 那个目录和那条 task/x 分支就再也没人认领了。
     * 回收器扫的是 {@code hub_task} 表，而这张表里根本没有它的行，
     * 于是它会一直躺在 {@code ~/ai-hub/worktrees} 下。
     *
     * <p>失败只记日志：调用方此刻正在处理一个更重要的异常，
     * 用清理失败的异常把它盖掉，用户会看到一个完全不相干的原因。
     */
    private void discardWorktree(HubProject project, String slug) {
        if (project == null || slug == null || worktreeService == null) {
            return;
        }
        try {
            worktreeService.remove(project.getLocalPath(), slug, true);
        } catch (RuntimeException e) {
            log.warn("建任务失败后回收工作区 {} 也失败了：{}", slug, e.getMessage());
        }
    }

    private void scheduleDispatchAfterCommit(HubTask task) {
        Runnable fire = () -> {
            try {
                dispatcher.dispatchNow(task);
            } catch (RuntimeException e) {
                // 派发失败不是致命的：5 秒轮询会把它捞起来
                log.warn("任务 {} 立即派发失败，等轮询兜底：{}", task.getTaskNo(), e.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    fire.run();
                }
            });
        } else {
            fire.run();
        }
    }

    /**
     * 从分析摘要里取出步数。
     *
     * <p>摘要形如 {@code 类型=文档(DOCUMENT)，复杂度=简单(SIMPLE)，拆解 1 步}。
     * 这里只取数字再自己拼量词 —— 早期是直接截"拆解 "之后的原文再加"步"，
     * 结果发给用户的回执变成"已拆成 1 步 步"，两个"步"叠在一起。
     * 文案是用户唯一会读的东西，这种错比逻辑错更扎眼。
     */
    private static String stepWord(HubTask task) {
        String s = task.getAnalysisSummary();
        if (s == null) {
            return "几步";
        }
        int i = s.indexOf("拆解 ");
        if (i < 0) {
            return "几步";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+")
                .matcher(s.substring(i + 3, Math.min(s.length(), i + 12)));
        return m.find() ? m.group() + " 步" : "几步";
    }

    private String agentName(HubTask task) {
        if (task.getPrimaryAgentId() == null) {
            return "Agent";
        }
        com.aihub.agent.entity.AgentRegistry a = agentMapper.selectById(task.getPrimaryAgentId());
        if (a == null) {
            return "Agent";
        }
        return a.getDisplayName() == null || a.getDisplayName().isBlank()
                ? a.getAgentKey() : a.getDisplayName();
    }

    /**
     * 用真实数据回答"任务怎么样了"。
     *
     * <p>为什么不交给模型答：任务状态是库里现成的事实。模型复述数字必然失真，
     * 而"查进度"恰恰是用户最不能接受胡说的场景。
     *
     * <p><b>已被 {@link ChannelCommands} 接管斜杠命令</b>，本方法现在只服务
     * 自然语言问进度（"我的活跑得怎么样了"）。但统计口径必须一起改 ——
     * 体检报告 S3：原来这里调 {@code taskService.list(null, 5)}，
     * {@code list} 的 {@code userId==null} 语义是"无登录态入口、代表整个中枢"，
     * 于是<b>任何白名单用户问一句进度，看到的都是所有人的任务标题</b>。
     * 现在改走 {@code listForViewer} / {@code summaryForViewer}，
     * 那里 {@code userId==null} 的语义是"没绑账号的人"，只看得到归属前的历史任务。
     */
    private String answerQuery(String text, ChannelSession session) {
        Long userId = session == null ? null : session.getUserId();
        boolean viewAll = viewAll(session);

        // 问到了具体任务号就答那一个。
        // 原实现完全不看 text，用户问"TASK-10020 现在什么状态？改了什么文件？"
        // 得到的是一份通用概况 —— 半个字都对不上他问的事。这是体检报告 S3 的另一半。
        String taskNo = firstTaskNo(text);
        if (taskNo != null) {
            String one = answerOneTask(taskNo, userId, viewAll);
            if (one != null) {
                return one;
            }
        }

        var summary = taskService.summaryForViewer(userId, viewAll);
        @SuppressWarnings("unchecked")
        var byStatus = (java.util.Map<String, Integer>) summary.get("byStatus");

        StringBuilder sb = new StringBuilder();
        sb.append("任务概况：共 ").append(summary.get("total")).append(" 个")
                .append("，执行中 ").append(summary.get("running"))
                .append("，今日新增 ").append(summary.get("today")).append("。\n");

        appendIf(sb, byStatus, TaskStatus.QUEUED, "排队");
        appendIf(sb, byStatus, TaskStatus.SUCCESS, "成功");
        appendIf(sb, byStatus, TaskStatus.FAILED, "失败");

        List<HubTask> recent = taskService.listForViewer(null, 5, userId, viewAll);
        if (recent.isEmpty()) {
            sb.append("\n还没有任何任务。");
        } else {
            sb.append("\n最近的任务：");
            for (HubTask t : recent) {
                sb.append("\n· ").append(t.getTaskNo()).append(" ")
                        .append(TaskStatus.label(TaskStatus.normalize(t.getStatus())))
                        .append(" — ").append(abbreviate(t.getTitle(), 24));
                // 带上分支名：用户问"改动在哪个分支"时往往没带任务号，
                // 不带这一句他就得先问"哪个任务"再问一次"哪个分支"。
                if (t.getBranchName() != null && !t.getBranchName().isBlank()) {
                    sb.append("（").append(t.getBranchName()).append("）");
                }
            }
        }
        return sb.toString();
    }

    /** 与 {@link ChannelCommands} 同口径：没绑账号不算团队长，绑了看 team_lead。 */
    private boolean viewAll(ChannelSession session) {
        Long userId = session == null ? null : session.getUserId();
        if (userId == null) {
            return false;
        }
        return teamLeadOf(userId);
    }

    /**
     * 从话里挑出任务号。
     *
     * <p>只认 {@code TASK-} 前缀 + 数字这种形态：用户说"10020 怎么样了"
     * 也认（补上前缀再查），但"今天几个任务"里的数字不会被当成任务号。
     * 不做模糊匹配是刻意的 —— 猜错任务号等于答错人的问题。
     */
    private static String firstTaskNo(String text) {
        if (text == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("TASK-(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(text);
        return m.find() ? "TASK-" + m.group(1) : null;
    }

    /**
     * 回答"某一个任务现在怎么样"。
     *
     * @return 任务不存在或无权限时返回 null，让调用方退回概况；
     *         这两个情况的措辞不同，所以不用同一个返回值表达
     */
    private String answerOneTask(String taskNo, Long userId, boolean viewAll) {
        HubTask t;
        try {
            t = taskService.getByNo(taskNo);
        } catch (RuntimeException e) {
            return null; // 查不到就是这个号不对，退回概况
        }
        if (t == null) {
            return null;
        }
        // 越权时不答详情，但也不装作没有这个任务 —— 后者会让用户以为号记错了
        boolean mine = t.getUserId() == null || (userId != null && t.getUserId().equals(userId));
        if (!mine && !viewAll) {
            return taskNo + " 不归你管，我不能把它的详情说给你。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(t.getTaskNo()).append(" ")
                .append(TaskStatus.label(TaskStatus.normalize(t.getStatus())))
                .append(" — ").append(abbreviate(t.getTitle(), 40)).append("\n");
        if (t.getPrimaryAgentId() != null) {
            sb.append("执行：").append(agentName(t)).append("\n");
        }
        // 分支 / 提交 / 合并这三行是"我的改动在哪儿"的标准答案，一直在库里躺着。
        // 之前问这句话，小明会派个 Agent 去 git 里查（又开一张工单），
        // 而这里本来就有 —— 见体检报告 S1 的姊妹问题。
        if (t.getBranchName() != null && !t.getBranchName().isBlank()) {
            sb.append("分支：").append(t.getBranchName()).append("\n");
        }
        if (t.getCommitSha() != null && !t.getCommitSha().isBlank()) {
            String sha = t.getCommitSha();
            sb.append("提交：").append(sha.length() > 8 ? sha.substring(0, 8) : sha).append("\n");
        }
        if (t.getMergeStatus() != null && !t.getMergeStatus().isBlank()) {
            sb.append("合并：").append(mergeLabelOf(t));
            if (t.getMergeNote() != null && !t.getMergeNote().isBlank()) {
                sb.append(" —— ").append(abbreviate(t.getMergeNote(), 120));
            }
            sb.append("\n");
        }
        String st = TaskStatus.normalize(t.getStatus());
        if (TaskStatus.FAILED.equals(st) && t.getErrorMessage() != null) {
            sb.append("失败原因：").append(abbreviate(t.getErrorMessage(), 300)).append("\n");
        }
        if (t.getResultSummary() != null && !t.getResultSummary().isBlank()) {
            sb.append("结果：").append(abbreviate(t.getResultSummary(), 400)).append("\n");
        }
        // diff_stat 只有一句"改动文件 N 个"，如实说清它是什么 ——
        // 任务详情页能看到真正的改动列表，微信里给不了（见体检报告 S8）
        if (t.getDiffStat() != null && !t.getDiffStat().isBlank()) {
            sb.append("改动：").append(t.getDiffStat()).append("\n");
        }
        if (TaskStatus.terminal(st)) {
            sb.append("（任务已结束，详情在管理后台的任务详情页）");
        } else {
            sb.append("（还在跑，完成后我发结果给你）");
        }
        return sb.toString();
    }

    /**
     * 合并状态说人话。
     *
     * <p>库里的值（MERGED/SKIPPED/FAILED）是给程序看的，直接回给用户
     * 等于让他猜英文单词什么意思。SKIPPED 尤其容易被读成"出错了"，
     * 它其实是"没合并，原因见后面的备注"。
     */
    private static String mergeLabelOf(HubTask t) {
        String st = t.getMergeStatus();
        if (st == null) {
            return "—";
        }
        return switch (st) {
            case "MERGED" -> "已合并";
            case "SKIPPED" -> "没有合并";
            case "FAILED" -> "合并失败";
            default -> st;
        };
    }

    private static void appendIf(StringBuilder sb, java.util.Map<String, Integer> m, String key, String label) {
        Integer v = m == null ? null : m.get(key);
        if (v != null && v > 0) {
            sb.append(label).append(" ").append(v).append("；");
        }
    }

    /**
     * 选项目：先看这句话点名了哪个，再看会话锚定的是哪个，最后才用唯一项目兜底。
     *
     * <p><b>这个顺序和它背后的取舍值得看清</b>：
     * <ol>
     *   <li><b>句子里点名的优先</b> —— 用户说"在 mgiot-pms 里改个登录"，
     *       即使这段对话之前锚在别的项目，也该按这句话走（并且下面会把锚点改过去）。</li>
     *   <li><b>其次看会话锚点</b> —— 用户上一句说了项目，这一句只说"再改一下"，
     *       要接得上。这是会话级绑定的全部意义。</li>
     *   <li><b>最后才兜底</b> —— 只有在"整个中枢只有一个 ACTIVE 项目"时才自动用它。
     *       有多个项目就返回 null，由调用方反问用户。</li>
     * </ol>
     *
     * <p><b>为什么不再"认不出就用第一个项目"</b>：那是原来的实现，后果很实在 ——
     * 用户在 B 项目下说"改一下登录"，如果这句碰巧没带项目名，任务会开在 A 项目的
     * 仓库里，Agent 真的建 worktree、真的改文件、真的编译，最后回一句"改完了"。
     * 用户以为改的是 B，实际改的是 A，而且这个错误不会被任何一步拦住。
     * 反问一句的代价，比在错误仓库里改完要小得多。
     */
    private HubProject resolveProject(ChannelSession session, String text) {
        List<HubProject> active = visibleProjects(session);
        if (active.isEmpty()) {
            return null;
        }

        HubProject byName = matchByName(active, text);
        if (byName != null) {
            return byName;
        }

        // 会话锚点：绑过就直接用，不用每句话重复项目名
        Long bound = session.getProjectId();
        if (bound != null) {
            for (HubProject p : active) {
                if (bound.equals(p.getId())) {
                    return p;
                }
            }
            // 锚定的项目被归档/删除了 —— 不能拿它建任务，也不能悄悄换成别的项目
            log.warn("会话 {} 锚定的项目 {} 已不在 ACTIVE 列表里，需要重新确认",
                    session.getId(), bound);
        }

        // 只有一个项目时不必问，直接用它
        if (active.size() == 1) {
            return active.get(0);
        }

        // 配了默认项目且确实存在，才用
        if (defaultProjectNo != null && !defaultProjectNo.isBlank()) {
            for (HubProject p : active) {
                if (defaultProjectNo.equals(p.getProjectNo())) {
                    return p;
                }
            }
            log.warn("配置的 hub.channel.default-project-no={} 不在 ACTIVE 项目里，忽略",
                    defaultProjectNo);
        }
        return null;
    }

    /**
     * 从这句话里认出项目。
     *
     * <p>同时匹配**名称**与**编号**：库里名称是「明景 PMS」，用户嘴上说「mgiot-pms」，
     * 这两个都对不上；但编号是 PMS、路径末段是 mgiot-pms —— 所以三样都试。
     * 名称对不上而路径对得上，是真实场景里最常见的一种。
     */
    private HubProject matchByName(List<HubProject> active, String text) {
        String t = text == null ? "" : text;
        if (t.isBlank()) {
            return null;
        }
        // 先比名称与编号（短、精确），再比路径末段（长、容易误碰）
        for (HubProject p : active) {
            if (p.getName() != null && !p.getName().isBlank() && t.contains(p.getName())) {
                return p;
            }
        }
        for (HubProject p : active) {
            if (p.getProjectNo() != null && !p.getProjectNo().isBlank()
                    && containsWord(t, p.getProjectNo())) {
                return p;
            }
        }
        for (HubProject p : active) {
            String dir = lastSegment(p.getLocalPath());
            if (dir != null && containsWord(t, dir)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 按词边界匹配，避免 "PMS" 命中 "PMSServer" 这类误判。
     *
     * <p>大小写不敏感：用户手打 "mgiot-pms" 与库里的 "mgiot-pms" 应当视为同一个，
     * 但用户也可能写 "Mgiot-PMS"。
     */
    private static boolean containsWord(String text, String word) {
        if (word == null || word.isBlank()) {
            return false;
        }
        return java.util.regex.Pattern
                .compile("(?i)(?<![a-z0-9-])" + java.util.regex.Pattern.quote(word) + "(?![a-z0-9-])")
                .matcher(text)
                .find();
    }

    private static String lastSegment(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String p = path.replaceAll("/+$", "");
        int i = p.lastIndexOf('/');
        return i < 0 ? p : p.substring(i + 1);
    }

    /**
     * 项目认不出来时的回话：列清楚有哪些项目，让用户说一句就行。
     *
     * <p>不带"我猜你要的是 XX"这种半吊子建议 —— 猜错就会在错误仓库里动刀。
     */
    private Routed askWhichProject(ChannelSession session) {
        List<HubProject> active = visibleProjects(session);
        if (active.isEmpty()) {
            return new Routed(Kind.QUERY,
                    "我理解这是要干活，但你能用的项目里还没有任何在用的项目。\n"
                            + "请先在「项目中心」登记一个项目（工作目录必须是 WSL Linux 原生路径），"
                            + "再告诉我做什么。", null);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("这句话我能派活，但不确定要改哪个项目 —— 多个项目之间我不猜，猜错会在错的仓库里动手。\n\n");
        sb.append("现在有这些项目：\n");
        for (HubProject p : active) {
            sb.append("· ").append(safe(p.getName(), p.getProjectNo()));
            if (p.getProjectNo() != null && !p.getProjectNo().isBlank()) {
                sb.append("（").append(p.getProjectNo()).append("）");
            }
            sb.append(" — ").append(safe(p.getLocalPath(), "未设置路径")).append("\n");
        }
        sb.append("\n你可以直接说「在 ").append(safe(active.get(0).getName(), "第一个")).append(" 里……」，");
        sb.append("我记住之后，这段对话后面就不用再重复项目名了。");
        return new Routed(Kind.QUERY, sb.toString(), null);
    }

    /**
     * 这个会话能用哪些项目。
     *
     * <p>口径与 {@code IdentityService} 的项目清单、项目中心列表完全一致：
     * 团队长看全部，普通成员看"自己负责的 + 公共的"。
     *
     * <p><b>为什么必须一致</b>：这三处只要有一处放宽，就会出现
     * "页面上看不到、微信里却能派过去"—— 用户的授权边界变成了摆设。
     * 反过来只要有一处收紧，就会看到"小明说没有这个项目，可页面上明明有"。
     *
     * <p><b>为什么不在会话上存"能看哪些项目"</b>：会话的生命周期比授权长得多。
     * 一个人今天不是团队长、明天升了，旧会话里缓存的清单就是错的，
     * 而且错得很隐蔽 —— 只有他换到新项目上才会发现。
     */
    private List<HubProject> visibleProjects(ChannelSession session) {
        Long userId = session == null ? null : session.getUserId();
        if (userId == null) {
            // 没绑系统账号的微信（或 WeClaw 推断出来的身份）：只给公共项目。
            // 这类身份背后没有一个真实的人，"他能改哪个仓库"没有依据，
            // 所以只给所有人都能用的那些。
            return publicProjects();
        }
        try {
            if (teamLeadOf(userId)) {
                return projectMapper.selectActive();
            }
            return projectMapper.selectActiveForUser(userId);
        } catch (RuntimeException e) {
            log.warn("读取会话 {} 可用项目失败：{}", session.getId(), e.getMessage());
            return List.of();
        }
    }

    /** 没绑账号时能看到的项目：只有公共的（owner_user_id 为 NULL）。 */
    private List<HubProject> publicProjects() {
        try {
            return projectMapper.selectActive().stream()
                    .filter(p -> p.getOwnerUserId() == null)
                    .toList();
        } catch (RuntimeException e) {
            log.warn("读取公共项目失败：{}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 这句话点名的项目里，有哪些是"在册但不归这个人管"的。
     *
     * <p>单独查一次全量而不是复用 {@link #visibleProjects}：这一趟专门用来
     * 区分"压根没有这个项目"和"有这个项目但你无权用"——
     * 不区分的话，用户看到的回复永远是"不确定要改哪个项目"，
     * 他会以为是系统没认出来，于是反复换说法，而真正的原因是权限。
     */
    private HubProject matchInvisible(ChannelSession session, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            List<HubProject> all = projectMapper.selectActive();
            HubProject hit = matchByName(all, text);
            if (hit == null) {
                return null;
            }
            for (HubProject p : visibleProjects(session)) {
                if (p.getId().equals(hit.getId())) {
                    return null; // 其实看得到，说明是别的原因没选它
                }
            }
            return hit;
        } catch (RuntimeException e) {
            log.warn("检查项目归属失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 认出了项目但不归这个人管时的回话。
     *
     * <p><b>为什么明说不给而不是含糊过去</b>：含糊的话用户会以为是自己没说清，
     * 一直换说法；说明白了，他知道该找谁，也知道系统确实有这个项目。
     */
    private Routed refuseForeignProject(ChannelSession session, HubProject project) {
        log.warn("会话 {}（用户 {}）点名了不归自己的项目 {}，已拒绝",
                session == null ? null : session.getId(),
                session == null ? null : session.getUserId(), project.getId());
        StringBuilder sb = new StringBuilder();
        sb.append("「").append(safe(project.getName(), project.getProjectNo()))
                .append("」不归你负责，我不能在这个仓库里动手。\n");
        List<HubProject> mine = visibleProjects(session);
        if (mine.isEmpty()) {
            sb.append("你名下现在也没有可用的项目。需要的话请团队长在「项目中心」把这个项目指给你，"
                    + "或者注册一个你自己的项目。");
        } else {
            sb.append("你能用的是：\n");
            for (HubProject p : mine) {
                sb.append("· ").append(safe(p.getName(), p.getProjectNo()))
                        .append(" — ").append(safe(p.getLocalPath(), "未设置路径")).append("\n");
            }
        }
        return new Routed(Kind.QUERY, sb.toString(), null);
    }
    /**
     * 这个人是不是团队长。
     *
     * <p>查 {@code sys_user.team_lead}。这里没有走 {@code UserService}：
     * hub-channel 依赖 hub-system，本身就能用它的 mapper，而多绕一层的
     * 唯一好处是复用三行判断，代价是多一个跨模块耦合点。
     */
    private boolean teamLeadOf(Long userId) {
        try {
            com.aihub.system.entity.SysUser u = userMapper.selectById(userId);
            return u != null && Boolean.TRUE.equals(u.getTeamLead());
        } catch (RuntimeException e) {
            log.warn("判断用户 {} 是否团队长失败，按普通成员处理：{}", userId, e.getMessage());
            return false;
        }
    }

    /**
     * 会话还没锚定项目时，把它锚到这次认出来的项目上。
     *
     * <p>用 SQL 单独更新而不是 {@code updateById}：实体是在处理消息中途读出来的，
     * 有些字段（比如 context_token）此刻可能是旧值，整行写回会把它们覆盖掉，
     * 而紧接着就要用 context_token 回复用户。
     *
     * <p>失败只 warn 不抛：绑定是"下次更省事"的增强，不该让这次任务建不成。
     */
    private void bindProjectIfNeeded(ChannelSession session, HubProject project) {
        if (session == null || project == null || project.getId() == null) {
            return;
        }
        if (project.getId().equals(session.getProjectId())) {
            return;
        }
        try {
            sessionMapper.bindProject(session.getId(), project.getId());
            session.setProjectId(project.getId());
            log.info("会话 {} 锚定项目 {}（{}）", session.getId(),
                    safe(project.getName(), project.getProjectNo()), project.getId());
        } catch (RuntimeException e) {
            log.warn("会话 {} 绑定项目 {} 失败：{}", session.getId(), project.getId(), e.getMessage());
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String safe(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
