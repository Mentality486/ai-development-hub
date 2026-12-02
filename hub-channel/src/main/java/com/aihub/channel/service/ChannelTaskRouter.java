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
     * 默认项目编号（{@code hub_project.project_no}）。
     *
     * <p>微信里只说"帮我把 XX 改一下"时，没指定是哪个项目。留空则取第一个 ACTIVE 项目。
     * 配了这个值可以钉死，避免多项目时派错地方。
     */
    @Value("${hub.channel.default-project-no:}")
    private String defaultProjectNo;

    public ChannelTaskRouter(CommandService commandService,
                             TaskService taskService,
                             TaskDispatcher dispatcher,
                             WorktreeService worktreeService,
                             HubProjectMapper projectMapper,
                             com.aihub.agent.mapper.AgentRegistryMapper agentMapper) {
        this.commandService = commandService;
        this.taskService = taskService;
        this.dispatcher = dispatcher;
        this.worktreeService = worktreeService;
        this.projectMapper = projectMapper;
        this.agentMapper = agentMapper;
    }

    /**
     * 分流结果。
     *
     * @param kind   走的是哪一档
     * @param reply  立刻回给用户的话（任务类是一句"接下来会怎样"，不是最终结果）
     * @param taskNo 建了任务时的任务号，没建为 null
     */
    public record Routed(Kind kind, String reply, String taskNo) {
    }

    public enum Kind { CHAT, QUERY, TASK }

    /**
     * 判定并执行。
     *
     * @param session 渠道会话，任务会挂到这个会话上 —— 这是任务结束后能找到
     *                "该回报给谁"的唯一线索，必须在建任务时就写进 conversation_id。
     */
    public Routed route(ChannelSession session, String text) {
        CommandService.IntentResult intent = commandService.detect(text);
        log.info("微信意图判定：{}（{}），会话={}", intent.intent(), intent.reason(), session.getSessionKey());

        return switch (intent.intent()) {
            case CREATE_TASK -> createTask(session, text);
            case QUERY -> new Routed(Kind.QUERY, answerQuery(text), null);
            // UNKNOWN 也按聊天处理：判不出来不该冷场
            default -> new Routed(Kind.CHAT, null, null);
        };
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
        HubProject project = resolveProject(text);
        if (project == null) {
            return new Routed(Kind.QUERY,
                    "我理解这是要干活，但没有可用的项目，没法建任务。\n"
                            + "请先在「项目中心」添加一个项目（工作目录必须是 WSL Linux 原生路径）。", null);
        }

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
                    null,
                    // requestId 用 worktree 名：同一条微信消息被重投时，
                    // WeChatInboundService 已经按 externalMsgId 去重过，
                    // 这里再兜一层，避免并发下建出两个任务。
                    slug,
                    session.getId()));
        } catch (BusinessException e) {
            log.warn("微信任务创建失败：{}", e.getMessage());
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
     */
    private String answerQuery(String text) {
        var summary = taskService.summary();
        @SuppressWarnings("unchecked")
        var byStatus = (java.util.Map<String, Integer>) summary.get("byStatus");

        StringBuilder sb = new StringBuilder();
        sb.append("任务概况：共 ").append(summary.get("total")).append(" 个")
                .append("，执行中 ").append(summary.get("running"))
                .append("，今日新增 ").append(summary.get("today")).append("。\n");

        appendIf(sb, byStatus, TaskStatus.QUEUED, "排队");
        appendIf(sb, byStatus, TaskStatus.SUCCESS, "成功");
        appendIf(sb, byStatus, TaskStatus.FAILED, "失败");

        List<HubTask> recent = taskService.list(null, 5);
        if (recent.isEmpty()) {
            sb.append("\n还没有任何任务。");
        } else {
            sb.append("\n最近的任务：");
            for (HubTask t : recent) {
                sb.append("\n· ").append(t.getTaskNo()).append(" ")
                        .append(TaskStatus.label(TaskStatus.normalize(t.getStatus())))
                        .append(" — ").append(abbreviate(t.getTitle(), 24));
            }
        }
        return sb.toString();
    }

    private static void appendIf(StringBuilder sb, java.util.Map<String, Integer> m, String key, String label) {
        Integer v = m == null ? null : m.get(key);
        if (v != null && v > 0) {
            sb.append(label).append(" ").append(v).append("；");
        }
    }

    /** 选项目：文本里提到项目名就认它，否则用配置的默认项目，再否则取第一个 ACTIVE。 */
    private HubProject resolveProject(String text) {
        List<HubProject> active = projectMapper.selectActive();
        if (active.isEmpty()) {
            return null;
        }
        String t = text == null ? "" : text;
        for (HubProject p : active) {
            if (p.getName() != null && !p.getName().isBlank() && t.contains(p.getName())) {
                return p;
            }
        }
        if (defaultProjectNo != null && !defaultProjectNo.isBlank()) {
            for (HubProject p : active) {
                if (defaultProjectNo.equals(p.getProjectNo())) {
                    return p;
                }
            }
            log.warn("配置的 hub.channel.default-project-no={} 不在 ACTIVE 项目里，退回第一个项目",
                    defaultProjectNo);
        }
        return active.get(0);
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
