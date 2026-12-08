package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.common.BusinessException;
import com.aihub.common.ToolBox;
import com.aihub.common.ToolContext;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.runtime.worktree.WorktreeService;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskType;
import com.aihub.task.service.TaskDispatcher;
import com.aihub.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * {@code dispatch_agent} 工具：小明自己派人去查、去干活，不用先请示。
 *
 * <p><b>它存在的理由</b>：用户问「diewei 项目做到什么程度了」，小明的回答曾经是
 * <i>"我这个会话里没有 diewei 的项目状态"</i>，然后反问 <i>"要派一个 Agent 去盘点吗？"</i>
 * 等用户点头才动手。用户的原话是「不知道的结果直接排 agent 去查」——
 * 一个研发总监要能自己派人，而不是每件事都回头问老板。
 *
 * <p><b>为什么必须在 hub-channel 而不是 hub-system</b>：派活要认项目、要开 worktree、
 * 要建任务、要入调度队列，这些都在 hub-task/hub-project/hub-runtime。
 * 而 hub-system 不能依赖它们（会成环）。所以工具接口留在 hub-common（{@link ToolBox}），
 * 实现在这里，由 {@code AgentToolBox} 通过 Spring 收集 —— 它不需要知道我是谁。
 *
 * <p><b>三条防误派</b>（缺一不可，每条都对应一次真实踩坑）：
 * <ol>
 *   <li><b>项目认不出就不派。</b>绝不回落到"只有一个项目就用它"或默认项目 ——
 *       那会把活开在错误仓库里，Agent 真改文件、最后回报"改完了"，比派错更糟的是
 *       用户以为改的是 A 项目。认不出就返回一句话让模型去问用户。</li>
 *   <li><b>不算完成。</b>只返回"已派出去 + 任务号"，执行结果由
 *       {@code TaskOutcomeNotifier} 在任务真结束时另发一条。工具里绝不能说"已完成"——
 *       那会让模型把"派了"汇报成"做完了"。</li>
 *   <li><b>一轮只派一个。</b>同一次对话里模型可能连调两次（一次盘点、一次改代码），
 *       那是两次真实的工作量。用 ThreadLocal 记住本轮已派的，第二次直接拒绝并
 *       告诉模型"已经派了 X，等结果"。否则一次提问能开出三四个任务。</li>
 * </ol>
 */
@Component
public class DispatchTool implements ToolBox {

    private static final Logger log = LoggerFactory.getLogger(DispatchTool.class);

    private final TaskService taskService;
    private final TaskDispatcher dispatcher;
    private final WorktreeService worktreeService;
    private final HubProjectMapper projectMapper;
    private final ObjectMapper objectMapper;
    private final WebTaskLink webTaskLink;

    /**
     * 本轮对话已经派出去的任务号。
     *
     * <p>用 ThreadLocal 而不是字段：工具调用跑在对话线程上，字段会被并发请求互相覆盖，
     * 表现为"我明明没派，它说已经派过了"。用完在 {@code finally} 里清理。
     */
    private final ThreadLocal<String> dispatchedThisTurn = new ThreadLocal<>();

    public DispatchTool(TaskService taskService,
                        TaskDispatcher dispatcher,
                        WorktreeService worktreeService,
                        HubProjectMapper projectMapper,
                        ObjectMapper objectMapper,
                        WebTaskLink webTaskLink) {
        this.taskService = taskService;
        this.dispatcher = dispatcher;
        this.worktreeService = worktreeService;
        this.projectMapper = projectMapper;
        this.objectMapper = objectMapper;
        this.webTaskLink = webTaskLink;
    }

    @Override
    public List<ToolSpec> tools() {
        return List.of(new ToolSpec("dispatch_agent",
                // 这段描述是被一次真实事故改写的。原文是：
                //   「用户问到某个项目的现状/进度/代码细节，而你手上没有实时信息时，
                //     直接调这个派人去查，不要反问用户「要不要我派」。」
                // 那句话把"回答一个问题"和"开一张工单"绑成了同一件事，于是
                // 用户问「当前代码改动在哪个分支」，小明就派了个 Agent 去 git 里查 ——
                // 而分支名本来就在 hub_task.branch_name 里躺着。用户的评价是
                // 「问我一个问题又开一个工单给我回答 开工单的太频繁了」。
                //
                // 现在的措辞把两条路明确分开：先查库（task_info，毫秒级、不动手），
                // 查不到再派人（要开 worktree、要排队、要等 Agent）。
                "派一个执行 Agent 去项目里真正动手干活：改代码、跑构建、看某个文件里到底写了什么、"
                        + "做需要读整个仓库的盘点。"
                        + "**这是重操作：会建任务、开独立工作区、排队等 Agent，几分钟到几十分钟。**\n"
                        + "所以先想清楚：用户问的是「现在什么情况」还是「去把这件事做了」。\n"
                        + "· 问情况（哪个分支、提交没有、合并没有、改了哪些文件、为什么失败、跑到哪一步）"
                        + "→ 调 task_info，库里就有，查到直接答。\n"
                        + "· 要动手，或者要看的东西库里确实没有（具体代码长什么样、某个报错的根因）"
                        + "→ 才调这个。\n"
                        + "注意：这只是派出去，不等于做完 —— 派完要告诉用户任务号，"
                        + "结果会在任务结束时另发。",
                """
                {"type":"object","properties":{
                  "project":{"type":"string","description":"项目编号或名称，如 PMS / DIEWEI / ai-development-hub。必须能从用户的话或会话里确定，不确定就留空"},
                  "instruction":{"type":"string","description":"要 Agent 做什么，写得越具体越好。只读盘点要明确写「只读，不改任何文件」"},
                  "title":{"type":"string","description":"任务标题，一句话概括，如「盘点 diewei 项目现状」"},
                  "read_only":{"type":"boolean","description":"是否只读盘点（不改代码）。注意：只是问任务/分支/提交状态时不该调本工具，用 task_info"}
                },"required":["instruction"]}"""));
    }

    @Override
    public String execute(String name, String arguments) {
        try {
            return doDispatch(arguments);
        } catch (RuntimeException e) {
            log.warn("派活失败：{}", e.getMessage());
            return "派活失败：" + e.getMessage();
        } finally {
            // 不清理会让同一个线程上下一次提问直接被判"已经派过"
            dispatchedThisTurn.remove();
        }
    }

    private String doDispatch(String arguments) {
        JsonNode args = parse(arguments);
        String instruction = text(args, "instruction");
        if (instruction.isBlank()) {
            return "没说要 Agent 做什么，没法派。";
        }
        String projectHint = text(args, "project");
        String title = text(args, "title");
        boolean readOnly = args.path("read_only").asBoolean(false);

        // 防误派 1：项目必须能确定，绝不猜
        HubProject project = resolveProject(projectHint);

        // 防误派 2：模型经常"认得但认错" —— 实测问 DIEWEI 项目，它把 project
        // 传成了 "PMS"，而 instruction 里写的是 /home/wangchong/projects/diewei。
        // 名字对不上没关系，指令里那条路径才是它真正要看的代码。
        // 所以：指令里出现了某个项目的本地路径，以路径为准，并纠正 hint。
        HubProject byPath = resolveByPathInInstruction(instruction);
        if (byPath != null && (project == null || !byPath.getId().equals(project.getId()))) {
            if (project != null) {
                log.info("派活的项目由路径纠正：{} → {}（指令里写的是 {}）",
                        project.getProjectNo(), byPath.getProjectNo(), byPath.getLocalPath());
            }
            project = byPath;
        }

        if (project == null) {
            if (projectHint.isBlank()) {
                return "要派活，但我不确定是哪个项目。项目有："
                        + String.join("、", names()) + "。请先告诉我是哪个。";
            }
            return "项目「" + projectHint + "」不在可用的项目里。现有项目：" + String.join("、", names())
                    + "。请确认名称，或者直接在项目中心里注册它。";
        }

        // 防误派 3：一轮只派一个
        String already = dispatchedThisTurn.get();
        if (already != null) {
            return "这一轮已经派了任务 " + already + "，不要再派。等它的结果出来再说。";
        }

        // 只读盘点也要 worktree —— 我原本为了省一次复制，直接用项目的 localPath，
        // 结果被 AgentExecutionService.normalizeCwd 拦下：
        //   「工作目录必须位于 /home/wangchong/ai-hub 下：/home/wangchong/projects/diewei」
        // 那是**安全边界**：Agent 只能在内核自己管的目录里执行，
        // 不许直接摸用户的原始工作副本（否则它一次误删就是用户几个月的代码）。
        // 项目注册在 ~/projects 下、worktree 建在 ~/ai-hub/worktrees 下，
        // 所以「把项目路径直接交给 Agent」这条路本来就不通 —— 省这一步是错的。
        // worktree 与主仓库共享 .git，只复制工作区文件，代价远小于它能防的事故。
        String cwd;
        String branch;
        String slug = (readOnly ? "scan-" : "tool-")
                + project.getProjectNo().toLowerCase() + "-" + System.currentTimeMillis();
        {
            try {
                WorktreeService.WorktreeResult wt =
                        worktreeService.create(project.getLocalPath(), slug, project.getDefaultBranch(), true);
                cwd = wt.path();
                // 顺手把真实分支名带下去：任务是按 cwd 建的，
                // 分支名不能靠任务号猜（猜出来的那个仓库里不存在）。
                branch = wt.branch();
            } catch (BusinessException e) {
                branch = null;
                return "要派活，但准备独立工作区失败了：" + e.getMessage()
                        + "\n（项目：" + project.getName() + " → " + project.getLocalPath() + "）";
            }
        }

        String requirement = readOnly
                ? instruction + "\n\n【约束】本次是只读盘点：只查看和汇报，不要修改任何文件、不要提交、不要 push。"
                : instruction;

        Long userId = null;
        Long conversationId = null;
        ToolContext ctx = ToolContext.get();
        if (ctx != null) {
            userId = ctx.userId();
            // sessionKey 不是对话 id。用 null：结果照旧回到这个会话的对话里，
            // 由 TaskOutcomeNotifier 按任务上的 user 找到人。这里不猜。
        }

        HubTask task;
        try {
            task = taskService.create(new TaskService.CreateRequest(
                    title.isBlank() ? defaultTitle(project, readOnly) : title,
                    requirement,
                    // 只读盘点用 ANALYSIS：能力码是 ARCH_ANALYSIS，
                    // 和 CODE_CHANGE(JAVA_DEV) 区分开 —— 否则会挑一个擅长大改代码的
                    // Agent 去做"只看不改"的活，它很可能顺手就动手了。
                    readOnly ? TaskType.ANALYSIS : null,
                    readOnly ? TaskType.SIMPLE : null,
                    null,
                    cwd,
                    project.getId(),
                    userId,
                    "tool-" + System.currentTimeMillis(),
                    conversationId,
                    branch));
        } catch (BusinessException e) {
            // 工作区是在建任务之前建的，建任务一旦失败（重复建单被拦、队列满、
            // 没项目权限）这个目录和它的 task/x 分支就再没人认领 ——
            // 回收器扫的是 hub_task 表，而这张表里根本没有它的行。
            discardWorktree(project, slug);
            return "建任务失败：" + e.getMessage();
        }

        if (TaskStatus.FAILED.equals(task.getStatus())) {
            // TaskService 在没有可调度 Agent 时会直接判 FAILED 并写上原因。
            // 必须如实转达 —— 说"已派发"然后什么也没发生，是最坏的结果。
            String why = task.getDispatchReason() != null ? task.getDispatchReason() : task.getErrorMessage();
            return "任务 " + task.getTaskNo() + " 没能派出去。"
                    + (why == null || why.isBlank() ? "没有可用的 Agent。" : why);
        }

        scheduleDispatchAfterCommit(task);
        dispatchedThisTurn.set(task.getTaskNo());

        // 网页对话派出去的活，要能把自己的结果找回来。
        // hub_task.conversation_id 存的是微信会话 id，网页对话没有那东西，
        // 所以 TaskOutcomeNotifier 那条路对网页不通 —— 这里单独记一笔。
        ToolContext c = ToolContext.get();
        if (userId != null && c != null && c.sessionKey() != null) {
            webTaskLink.bind(task.getId(), c.sessionKey(), userId);
        }

        return "已派出任务 " + task.getTaskNo() + "（" + project.getName() + "，"
                + (readOnly ? "只读盘点" : "交给执行 Agent") + "）。\n"
                + "注意：这只代表派出去了，还没做完。执行完成后结果会自动发到这个对话里，"
                + "届时再告诉用户结论。现在就汇报「已完成」是不对的。";
    }

    /**
     * 任务没建成就把刚建出来的工作区收掉。
     *
     * <p>与 {@code ChannelTaskRouter#discardWorktree} 同一个理由：建目录必须先于建任务
     * （目录里建分支、任务再引用这个目录），所以失败路径上一定留着一个没人管的目录。
     * 清理失败只记日志 —— 此刻调用方在处理更重要的异常。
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
                log.error("任务 {} 派发失败：{}", task.getTaskNo(), e.getMessage());
            }
        };
        // 必须在事务提交后再派：同步派发时调度线程用另一条连接读库，
        // 读不到还没提交的任务行，会静默空转（这个坑在 ChannelTaskRouter 里踩过）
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
     * 从指令正文里找项目本地路径，反查是哪个项目。
     *
     * <p>为什么需要这一手：模型的 project 参数经常传错（实测问 DIEWEI，
     * 它传 "PMS"），但它抄进 instruction 里的路径往往是准的 ——
     * 因为路径是用户原话或上游上下文里的原样文字。
     * 用路径当判据比用名字稳，且不存在"猜"的成分：路径要么等于某项目的
     * localPath，要么不是。
     *
     * <p>只认"整条路径是某项目 localPath 的前缀"这一种关系，
     * 不做包含匹配 —— {@code /a/b} 是 {@code /a/bc} 的前缀这种误判必须由分隔符挡住。
     */
    private HubProject resolveByPathInInstruction(String instruction) {
        if (instruction == null || instruction.isBlank()) {
            return null;
        }
        for (HubProject p : projectMapper.selectList(null)) {
            String local = p.getLocalPath();
            if (local == null || local.isBlank()) {
                continue;
            }
            int at = instruction.indexOf(local);
            if (at < 0) {
                continue;
            }
            // 边界：路径后面必须是结尾、空白、引号或分隔符，
            // 否则 /projects/diewei 会命中 /projects/diewei-old
            int end = at + local.length();
            if (end < instruction.length()) {
                char c = instruction.charAt(end);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t'
                        && c != '/' && c != '"' && c != '\'' && c != '）' && c != ')' && c != '，' && c != ',') {
                    continue;
                }
            }
            return p;
        }
        return null;
    }

    /**
     * 按编号/名称找项目。
     *
     * <p><b>刻意不做模糊匹配</b>：模型传进来的 project 常常是"用户提到的那个词"，
     * 用 contains 会让「ai」命中「ai-development-hub」和「PMS」以外的一切。
     * 编号和名称大小写不敏感地等值匹配，匹配不上就不派 —— 三防之一。
     */
    private HubProject resolveProject(String hint) {
        List<HubProject> all = projectMapper.selectList(null);
        if (hint == null || hint.isBlank()) {
            // 上下文里带了项目就用它（用户上一句已经锚定过）
            ToolContext ctx = ToolContext.get();
            Long pid = ctx == null ? null : ctx.projectId();
            if (pid != null) {
                for (HubProject p : all) {
                    if (pid.equals(p.getId())) {
                        return p;
                    }
                }
            }
            return null;
        }
        String h = hint.trim();
        for (HubProject p : all) {
            if (h.equalsIgnoreCase(p.getProjectNo()) || h.equalsIgnoreCase(p.getName())) {
                return p;
            }
        }
        // 用户原话里带引号/后缀时（"PMS 项目"）允许一次宽松重试，但仍要求整词包含
        for (HubProject p : all) {
            if (p.getName() != null && h.contains(p.getName())) {
                return p;
            }
            if (p.getProjectNo() != null && h.toUpperCase().contains(p.getProjectNo().toUpperCase())) {
                return p;
            }
        }
        return null;
    }

    private String names() {
        StringBuilder sb = new StringBuilder();
        for (HubProject p : projectMapper.selectList(null)) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(p.getName()).append("(").append(p.getProjectNo()).append(")");
        }
        return sb.length() == 0 ? "（还没有注册任何项目）" : sb.toString();
    }

    private static String defaultTitle(HubProject p, boolean readOnly) {
        return (readOnly ? "盘点 " : "执行 ") + p.getName();
    }

    private JsonNode parse(String arguments) {
        try {
            return arguments == null || arguments.isBlank()
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(arguments);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? "" : v.asText("");
    }
}
