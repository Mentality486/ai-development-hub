package com.aihub.channel.service;

import com.aihub.common.ToolBox;
import com.aihub.common.ToolContext;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.service.TaskDeliveryService;
import com.aihub.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code task_info} 工具：回答"这个任务现在什么情况"，<b>不派人、不开单</b>。
 *
 * <p><b>它存在的理由</b>（一次真实事故）：用户在微信里问
 * 「当前代码改动在哪个分支」，小明却调了 {@code dispatch_agent} 派了一个
 * Agent 去查 —— 于是又开了一张工单，跑了十几分钟，最后回报的内容
 * 在库里本来就有一行字段（{@code hub_task.branch_name}）直接读就有。
 * 用户的评价是「明显是问想一个工单处理的情况 又开一个工单给我回答 开工单的太频繁了」。
 *
 * <p>根因不是模型笨，是它<b>手上没有便宜的路</b>：唯一能把"现在什么情况"
 * 变成事实的工具是派活，而派活要开 worktree、要排队、要等 Agent。
 * 当"查一下"和"干一票"是同一个动作时，问一句话就变成一次施工。
 *
 * <p>所以这里补上那条便宜的路：分支、提交号、合并状态、改动清单、
 * 失败原因、当前步骤 —— 全部来自 {@code hub_task} 与 {@code hub_task_delivery}，
 * 一次 SQL，毫秒级。
 *
 * <p><b>为什么在 hub-channel 而不是 hub-system</b>：它要读 {@code hub_task}，
 * 而 hub-system 不能依赖 hub-task（会成环）。{@link ToolBox} 接口在 hub-common，
 * 实现放在能看见任务表的模块，由 {@code AgentToolBox} 收集 —— 它不需要知道我是谁。
 *
 * <p><b>权限</b>：不额外做校验，直接复用 {@link TaskService#listForViewer} 的口径。
 * 那里已经把"没绑账号只能看 user_id IS NULL"这条写进了 SQL，
 * 工具层再判一次只会出现两套判据。
 */
@Component
public class TaskInfoTool implements ToolBox {

    private static final Logger log = LoggerFactory.getLogger(TaskInfoTool.class);

    /** 一次最多列几条。太多会把微信消息撑爆，用户的耐心也只有几条。 */
    private static final int MAX_ROWS = 10;

    private final TaskService taskService;
    private final HubProjectMapper projectMapper;
    private final ObjectMapper objectMapper;
    /**
     * 交付物是可选依赖。
     *
     * <p>用 ObjectProvider 而不是直接注入：单测里手工 new 这个工具时
     * 不会去搭交付物那一套；没有它就少说一句"改了哪些文件"，
     * 但分支、状态、提交号这些主信息照常能答 —— 降级而不是罢工。
     */
    private final ObjectProvider<TaskDeliveryService> deliveryService;

    public TaskInfoTool(TaskService taskService,
                        HubProjectMapper projectMapper,
                        ObjectMapper objectMapper) {
        this(taskService, projectMapper, objectMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TaskInfoTool(TaskService taskService,
                        HubProjectMapper projectMapper,
                        ObjectMapper objectMapper,
                        ObjectProvider<TaskDeliveryService> deliveryService) {
        this.taskService = taskService;
        this.projectMapper = projectMapper;
        this.objectMapper = objectMapper;
        this.deliveryService = deliveryService;
    }

    @Override
    public List<ToolSpec> tools() {
        return List.of(new ToolSpec("task_info",
                "查任务和项目的现状：某个任务跑到哪一步、改动在哪个分支、提交号是什么、"
                        + "合并没有、改了哪些文件、为什么失败；或者某个项目最近有哪些任务。"
                        + "数据直接来自中枢数据库，毫秒级返回，不派人、不开工单。"
                        + "**用户问「改动在哪个分支」「那个任务怎么样了」「做到哪了」「结果是啥」"
                        + "这类问题时，先用这个查，查得到就直接答，不要调 dispatch_agent。**"
                        + "只有库里确实没有这个信息（比如要看具体代码长什么样）才需要派人。",
                """
                {"type":"object","properties":{
                  "task_no":{"type":"string","description":"任务号，如 TASK-10135。用户提到具体任务时传它"},
                  "project":{"type":"string","description":"项目编号或名称，如 PMS。用户问「PMS 最近怎么样」时传它"},
                  "limit":{"type":"integer","description":"列多少条，默认 5，最多 10"}
                }}"""));
    }

    @Override
    public String execute(String name, String arguments) {
        try {
            return doQuery(arguments);
        } catch (RuntimeException e) {
            // 工具出错要如实说，不能让模型以为"查不到"等于"没有"
            log.warn("查任务信息失败：{}", e.getMessage());
            return "查任务信息时出错了：" + e.getMessage() + "。这不代表没有任务，是查询本身失败了。";
        }
    }

    private String doQuery(String arguments) {
        JsonNode args = parse(arguments);
        String taskNo = text(args, "task_no");
        String projectHint = text(args, "project");
        int limit = clampLimit(args.path("limit").asInt(5));

        if (!taskNo.isBlank()) {
            return oneTask(taskNo);
        }

        Long projectId = null;
        String projectName = null;
        if (!projectHint.isBlank()) {
            HubProject p = findProject(projectHint);
            if (p == null) {
                return "找不到叫「" + projectHint + "」的项目。现有项目：" + names() + "。";
            }
            projectId = p.getId();
            projectName = p.getName();
        }
        return recentTasks(projectId, projectName, limit);
    }

    /**
     * 一个任务的完整现状。
     *
     * <p>字段顺序是照着人问话的顺序排的：先"到哪一步了"，再"谁在干"，
     * 然后才是"改在哪个分支、提交了什么、合并没有"。分支与提交放在
     * 失败原因之前，是因为用户问这句话时通常想知道"我的代码在哪"，
     * 而不是先看一堆报错。
     */
    private String oneTask(String taskNo) {
        HubTask t;
        try {
            t = taskService.getByNo(taskNo);
        } catch (RuntimeException e) {
            return "没有 " + taskNo + " 这个任务。任务号形如 TASK-10135，可以在任务中心看到。";
        }
        String st = TaskStatus.normalize(t.getStatus());

        StringBuilder sb = new StringBuilder();
        sb.append(t.getTaskNo()).append(" ").append(TaskStatus.label(st))
                .append(" — ").append(abbreviate(t.getTitle(), 60)).append("\n");

        // 分支与提交：这就是"改动在哪个分支"的标准答案，不需要派人去问 git
        if (notBlank(t.getBranchName())) {
            sb.append("分支：").append(t.getBranchName());
            if (notBlank(t.getWorktreePath())) {
                sb.append("（工作区 ").append(t.getWorktreePath()).append("）");
            }
            sb.append("\n");
        } else if (notBlank(t.getWorktreePath())) {
            sb.append("工作区：").append(t.getWorktreePath())
                    .append("（分支名没记下来，可能是建任务时问不到 git）\n");
        }
        if (notBlank(t.getCommitSha())) {
            sb.append("提交：").append(shortSha(t.getCommitSha())).append("\n");
        }
        if (notBlank(t.getMergeStatus())) {
            sb.append("合并：").append(mergeText(t)).append("\n");
        }
        if (notBlank(t.getDiffStat())) {
            sb.append("改动：").append(t.getDiffStat()).append("\n");
        }
        // 交付物里的文件清单比 diff_stat 具体，有就多说一句
        TaskDelivery d = deliveryOf(t.getId());
        if (d != null && notBlank(d.getChangedFiles())) {
            String[] lines = d.getChangedFiles().split("\n");
            sb.append("改了哪些文件（").append(lines.length).append(" 个）：\n");
            int n = 0;
            for (String line : lines) {
                if (n++ >= 8) {
                    sb.append("  …（还有 ").append(lines.length - 8).append(" 个）\n");
                    break;
                }
                sb.append("  ").append(line.trim()).append("\n");
            }
        }
        if (TaskStatus.FAILED.equals(st) && notBlank(t.getErrorMessage())) {
            sb.append("失败原因：").append(abbreviate(t.getErrorMessage(), 400)).append("\n");
        }
        if (notBlank(t.getResultSummary())) {
            sb.append("结果：").append(abbreviate(t.getResultSummary(), 500)).append("\n");
        }
        if (notBlank(t.getErrorMessage()) && !TaskStatus.FAILED.equals(st)) {
            // 非失败态也可能留着上一次的错误（重试过），说清楚它属于哪一轮
            sb.append("上一次的错误（已重试）：").append(abbreviate(t.getErrorMessage(), 200)).append("\n");
        }
        sb.append(TaskStatus.terminal(st)
                ? "（任务已结束）"
                : "（还在跑，完成后会自动把结果发给你）");
        return sb.toString();
    }

    /** 某个项目（或全局）最近的任务，一眼看清有没有在跑的、最近成了什么。 */
    private String recentTasks(Long projectId, String projectName, int limit) {
        List<HubTask> rows;
        Long userId = currentUserId();
        rows = taskService.listForProject(projectId, limit, userId);
        if (rows == null || rows.isEmpty()) {
            return projectName == null
                    ? "现在没有任务记录。"
                    : projectName + " 下面还没有任务记录。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(projectName == null ? "最近 " + rows.size() + " 个任务：" : projectName + " 最近 " + rows.size() + " 个任务：")
                .append("\n");
        for (HubTask t : rows) {
            sb.append("· ").append(t.getTaskNo()).append(" ")
                    .append(TaskStatus.label(TaskStatus.normalize(t.getStatus())))
                    .append(" — ").append(abbreviate(t.getTitle(), 40));
            if (notBlank(t.getBranchName())) {
                sb.append("（分支 ").append(t.getBranchName()).append("）");
            }
            sb.append("\n");
        }
        sb.append("要看某一个的详情，把任务号告诉我。");
        return sb.toString();
    }

    private TaskDelivery deliveryOf(Long taskId) {
        TaskDeliveryService svc = deliveryService == null ? null : deliveryService.getIfAvailable();
        if (svc == null || taskId == null) {
            return null;
        }
        try {
            return svc.of(taskId);
        } catch (RuntimeException e) {
            log.debug("读任务 {} 的交付物失败：{}", taskId, e.getMessage());
            return null;
        }
    }

    private static String mergeText(HubTask t) {
        String st = t.getMergeStatus();
        String note = t.getMergeNote();
        String base = switch (st) {
            case "MERGED" -> "已合并" + (notBlank(t.getMergeSha()) ? "（" + shortSha(t.getMergeSha()) + "）" : "");
            case "SKIPPED" -> "没有合并";
            case "FAILED" -> "合并失败";
            default -> st;
        };
        return notBlank(note) ? base + " —— " + abbreviate(note, 200) : base;
    }

    private HubProject findProject(String hint) {
        String h = hint.trim();
        List<HubProject> all = projectMapper.selectList(null);
        for (HubProject p : all) {
            if (h.equalsIgnoreCase(p.getProjectNo()) || h.equalsIgnoreCase(p.getName())) {
                return p;
            }
        }
        // 宽松一次：用户会说「PMS 项目」，但仍是整词包含而不是模糊猜测
        for (HubProject p : all) {
            if (notBlank(p.getName()) && h.contains(p.getName())) {
                return p;
            }
            if (notBlank(p.getProjectNo()) && h.toUpperCase().contains(p.getProjectNo().toUpperCase())) {
                return p;
            }
        }
        return null;
    }

    private String names() {
        List<String> parts = new ArrayList<>();
        for (HubProject p : projectMapper.selectList(null)) {
            parts.add(p.getName() + "(" + p.getProjectNo() + ")");
        }
        return parts.isEmpty() ? "（还没有注册任何项目）" : String.join("、", parts);
    }

    private static Long currentUserId() {
        ToolContext ctx = ToolContext.get();
        return ctx == null ? null : ctx.userId();
    }

    private static int clampLimit(int n) {
        if (n <= 0) {
            return 5;
        }
        return Math.min(n, MAX_ROWS);
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : sha.length() > 8 ? sha.substring(0, 8) : sha;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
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
