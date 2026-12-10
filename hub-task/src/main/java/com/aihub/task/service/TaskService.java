package com.aihub.task.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.common.BusinessException;
import com.aihub.common.SettingKeys;
import com.aihub.common.ErrorCode;
import com.aihub.task.dispatch.DispatchScorer;
import com.aihub.task.dispatch.TaskPlanner;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.entity.TaskType;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskLogMapper;
import com.aihub.task.mapper.TaskStepMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 任务中心：创建、分析、拆解、派发决策、状态迁移、查询。
 *
 * <p>分工：本类只做"想清楚该谁干、该拆几步"和状态机维护；
 * 真正拉起 Agent 执行的是 {@link TaskDispatcher}。分开的理由是执行会阻塞几十分钟，
 * 而分析必须立即返回给调用方（微信/后台都不能等）。
 */
@Service
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    private final HubTaskMapper taskMapper;
    private final TaskStepMapper stepMapper;
    private final TaskAgentMapper taskAgentMapper;
    private final TaskLogMapper logMapper;
    private final AgentRegistryMapper agentMapper;
    private final AgentCapabilityMapper capabilityMapper;
    /**
     * 只用来做路径校验（{@code normalizeCwdPublic}）和叫停正在跑的执行。
     *
     * <p>为什么复用执行服务里的那套规则而不是另写一份：路径合法性只有一处定义
     * 才不会出现"创建时放行、执行时拒绝"的割裂。这里刻意不直接调它执行任务，
     * 执行仍走 {@link TaskDispatcher}，职责不混。
     *
     * <p>叫停是个例外：{@code cancel/pause} 必须能打断正在跑的 ACP 调用，
     * 而 runId 只存在于执行服务的内存里，绕开它就没法真的停下来。
     */
    private final AgentExecutionService executionService;

    /**
     * 调度权重来源。可选：hub-task 不依赖 hub-system，单测里也没有这个 bean。
     *
     * <p>拿不到就用 {@link com.aihub.task.dispatch.DispatchScorer.Weights#DEFAULT}，
     * 也就是权重页面上线前的那套值 —— 读不到配置不能导致任务派不出去。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
            settingReaderProvider;

    /**
     * 撞唯一键后在新事务里回查已有任务。
     *
     * <p>必须走独立的 bean：{@code create} 带 {@code @Transactional}，
     * REPEATABLE READ 下读快照固定，catch 里直接查看不到别人刚提交的行。
     */
    private final TaskIdempotencyLookup idempotencyLookup;

    /**
     * 项目归属校验用。可选注入，理由同 {@code settingReaderProvider}：
     * hub-task 的单测里没有项目服务 bean。
     *
     * <p>但与 {@code SettingReader} 不同 —— 那个拿不到就退回默认值，
     * 这个拿不到必须<b>拒绝</b>（见 {@code requireProjectAccess}）。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.aihub.project.service.ProjectService> projectServiceProvider;

    /**
     * 任务进终态时作废它挂着的待审批单。
     *
     * <p>可选注入，理由同上面那个：hub-task 与 hub-approval 互相看不到对方。
     * 拿不到时退回 {@code ApprovalCloser.NONE}（什么都不做）而不是报错 ——
     * 收尾失败的代价比多留几张脏单大得多。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.aihub.common.ApprovalCloser> approvalCloserProvider;

    public TaskService(HubTaskMapper taskMapper,
                       TaskStepMapper stepMapper,
                       TaskAgentMapper taskAgentMapper,
                       TaskLogMapper logMapper,
                       AgentRegistryMapper agentMapper,
                       AgentCapabilityMapper capabilityMapper,
                       AgentExecutionService executionService,
                       org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                               settingReaderProvider,
                       TaskIdempotencyLookup idempotencyLookup) {
        this(taskMapper, stepMapper, taskAgentMapper, logMapper, agentMapper, capabilityMapper,
                executionService, settingReaderProvider, idempotencyLookup, null, null);
    }

    /**
     * 完整构造器。{@code projectServiceProvider} 由 Spring 注入；
     * 单测用上面那个 9 参的，此时拿不到项目服务 —— 只要用例不传 {@code projectId}
     * 就不会走到校验分支（{@code requireProjectAccess} 对 null 直接返回）。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public TaskService(HubTaskMapper taskMapper,
                       TaskStepMapper stepMapper,
                       TaskAgentMapper taskAgentMapper,
                       TaskLogMapper logMapper,
                       AgentRegistryMapper agentMapper,
                       AgentCapabilityMapper capabilityMapper,
                       AgentExecutionService executionService,
                       org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                               settingReaderProvider,
                       TaskIdempotencyLookup idempotencyLookup,
                       org.springframework.beans.factory.ObjectProvider<
                               com.aihub.project.service.ProjectService> projectServiceProvider,
                       org.springframework.beans.factory.ObjectProvider<
                               com.aihub.common.ApprovalCloser> approvalCloserProvider) {
        this.taskMapper = taskMapper;
        this.stepMapper = stepMapper;
        this.taskAgentMapper = taskAgentMapper;
        this.logMapper = logMapper;
        this.agentMapper = agentMapper;
        this.capabilityMapper = capabilityMapper;
        this.executionService = executionService;
        this.settingReaderProvider = settingReaderProvider;
        this.idempotencyLookup = idempotencyLookup;
        this.projectServiceProvider = projectServiceProvider;
        this.approvalCloserProvider = approvalCloserProvider;
    }

    private com.aihub.common.ApprovalCloser approvalCloser() {
        com.aihub.common.ApprovalCloser c = approvalCloserProvider == null
                ? null : approvalCloserProvider.getIfAvailable();
        return c == null ? com.aihub.common.ApprovalCloser.NONE : c;
    }

    private com.aihub.common.SettingReader settingReader() {
        com.aihub.common.SettingReader r = settingReaderProvider == null
                ? null : settingReaderProvider.getIfAvailable();
        return r == null ? com.aihub.common.SettingReader.NONE : r;
    }

    /**
     * 项目归属检查。
     *
     * <p><b>这是"派活"这一侧唯一的门</b>。{@code ProjectController} 的详情校验只管
     * "能不能看"，建任务走的是完全另一条路：{@code projectId} 直接从请求体里取，
     * 之前谁都没查过归属 —— 实测用普通成员的 token 发
     * {@code POST /api/tasks {"projectId":1}}，任务真的建出来并开始执行了。
     *
     * <p>放在 create 里而不是控制器里，是因为建任务的入口有两个
     * （Web 的 {@code TaskController}、微信的 {@code ChannelTaskRouter}），
     * 控制器上拦一次只能挡住一半。以后再加入口也不会漏。
     */
    private void requireProjectAccess(Long userId, Long projectId) {
        if (projectId == null) {
            // 不指定项目 = 在默认目录里跑，不涉及任何项目的数据
            return;
        }
        com.aihub.project.service.ProjectService svc = projectServiceProvider == null
                ? null : projectServiceProvider.getIfAvailable();
        if (svc == null) {
            // 拿不到项目服务时拒绝而不是放行：这个判断是用来收紧权限的，
            // 缺 bean 就放开等于单测里能跑、线上漏权限
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "无法校验项目归属（项目服务不可用），已拒绝这次派活");
        }
        svc.requireAccessible(userId, projectId, userId == null ? "当前调用方" : "当前用户");
    }

    /**
     * 同一句话在窗口内已经派过，就不再开第二个任务。
     *
     * <p>这条检查是补一次真实事故：用户在微信里先发了一张审批弹窗的截图，再补一句
     * "告诉那个工单是要改这个弹窗中的"，最后又问"当前代码改动在哪个分支"。
     * 三句话落在三个任务上 —— 前两个任务做的是同一件事（两棵提交树的 tree hash
     * 完全相同），第三个根本不需要开任务。用户的感受是"开工单太频繁了"。
     *
     * <p>为什么不能靠 {@code requestId} 幂等挡住：那个键在
     * {@code ChannelTaskRouter} / {@code DispatchTool} 里是
     * {@code wx-<会话>-<毫秒时间戳>} 拼出来的，人再发一遍时间戳必然不同，
     * 幂等永远不命中。它挡的是"同一条消息被重投"，挡不住"人又说了一遍"。
     *
     * <p>判定只看一件事：同一项目、窗口内、需求正文去掉空白与标点后一字不差。
     * 刻意不做语义相似度 —— 模糊匹配会拦掉"把刚才那个改法再改一遍"这类
     * 必须真的再开一单的请求，而漏拦一次的代价只是多一个任务，
     * 误拦一次的代价是话说了却没被听见。
     */
    void requireNoDuplicate(CreateRequest req) {
        if (req.projectId() == null) {
            // 没有项目就没有"同一件事"的参照物，不拦
            return;
        }
        int window = settingReader().intValue(SettingKeys.DUPLICATE_WINDOW_MINUTES, 30);
        if (window <= 0) {
            return; // 配成 0 = 关掉这个检查
        }
        String incoming = normalizeRequirement(req.requirement());
        if (incoming.isEmpty()) {
            return;
        }
        List<HubTask> recent = taskMapper.selectRecentByProject(
                req.projectId(), java.time.LocalDateTime.now().minusMinutes(window), 20);
        if (recent == null) {
            return;
        }
        for (HubTask t : recent) {
            if (!incoming.equals(normalizeRequirement(t.getRawRequirement()))) {
                continue;
            }
            String no = t.getTaskNo();
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "这句话 " + window + " 分钟内已经派过一次了（" + no + "，当前 "
                            + TaskStatus.label(t.getStatus())
                            + "）。同一个需求不重复开单：要跟进就看 " + no
                            + "，要让它再干一遍就用「重试」，确实是另一件事就换个说法再发");
        }
    }

    /**
     * 确认这个工作区目录没有被别的、还没收尾的任务占着。
     *
     * <p><b>为什么需要</b>（实测，不是推测）：{@code hub_task.worktree_path} 上没有唯一约束，
     * 而建任务时调用方显式传进来的 {@code cwd} 是<b>原样采用、不做任何占用检查</b>的。
     * 于是三个任务可以先后落在同一个目录里 —— TASK-10015/10016/10017 就是这样，
     * 三次建单都指向 {@code worktrees/TASK-RETRYDEMO}。第一个跑失败的 Agent 在里面
     * 留下一个编译不过的 {@code Broken.java}，之后每个新任务一进门就先编到别人的坏文件，
     * 几秒钟就判"编译验收未通过"，而它的需求原文是「只回复 OK 两个字，不要修改任何文件」。
     * 更糟的是失败原因会写进它自己的记录，看起来像是它自己搞坏的。
     *
     * <p><b>为什么排除 SUCCESS</b>：成功的任务改动已经合并回项目分支，工作区里就是
     * 项目当前的代码，拿它把用户挡在门外只会让人困惑。真正危险的是别人的半成品。
     *
     * <p><b>为什么 FAILED / CANCELLED 也算占用</b>：那正是"没处理完的改动" ——
     * 它们在 {@code worktree_cleaned_at} 之前一直留着上次的东西。新任务在这里开工，
     * 那份东西会被算进它的 diff，也会参与它自己的编译。
     *
     * @param cwd        要检查的工作区路径，null/空 时不检查（没有工作区就谈不上占用）
     * @param selfId     自己是哪个任务（重试时要把自己排除掉），新建任务传 null
     * @param activeOnly 只把"还在排队/执行中"的任务算占用。
     *                   建新任务时传 false（别人的失败半成品一样会毁掉你）;
     *                   重试时传 true（重试就是在原目录接着干，把"另一个早就失败的任务
     *                   也指着这里"算成占用，会让三个都失败的任务互相锁死，谁都重试不了）
     */
    void requireWorktreeFree(String cwd, Long selfId, boolean activeOnly) {
        if (cwd == null || cwd.isBlank()) {
            return;
        }
        List<HubTask> holders;
        try {
            holders = taskMapper.selectHoldingWorktree(cwd, selfId, activeOnly);
        } catch (RuntimeException e) {
            // 查不出来不能把用户挡在门外 —— 这是个防踩踏的检查，不是安全边界。
            // 挡错了的代价比漏挡一次大得多。
            log.warn("检查工作区占用失败，放行：{}", e.getMessage());
            return;
        }
        if (holders == null || holders.isEmpty()) {
            return;
        }
        HubTask h = holders.get(0);
        throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                "这个工作区里还有没处理完的任务（" + h.getTaskNo() + "，当前 "
                        + TaskStatus.label(h.getStatus()) + "，需求：" + abbreviate(h.getRawRequirement(), 40)
                        + "…）。两个任务共用一个目录会互相踩：它的半成品会被算进新任务的改动、"
                        + "也会让新任务一出门就编译失败。"
                        + "要复用它，先在任务中心把 " + h.getTaskNo() + " 处理掉（重试或合并），"
                        + "或者给新任务换一个独立工作区（不传 cwd 就会自动开一个）");
    }

    /**
     * 需求正文归一化：去掉所有空白与中英文标点，再转小写。
     *
     * <p>只去标点不做别的，是为了让"帮我看看PMS有没有bug"和
     * "帮我看看 PMS 有没有 bug。"被判成同一句话 —— 人重发时改动的基本只有这些。
     */
    static String normalizeRequirement(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                continue;
            }
            if ("，。、；：？！“”‘’（）《》【】…—～·,.;:?!\"'()<>[]{}~-_/\\|@#$%^&*+=`".indexOf(c) >= 0) {
                continue;
            }
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /**
     * 创建任务的入参。
     *
     * <p>{@code conversationId} 是渠道会话 id（{@code hub_channel_session.id}），
     * 只有"从微信发起"的任务才有值。它决定了任务结束后要不要回报给用户 ——
     * 没有它，任务跑完就只是库里多了一条 SUCCESS，微信那头永远等不到消息。
     * Web 端建的任务传 null，不会触发任何回报。
     */
    public record CreateRequest(String title, String requirement, String taskType,
                                String complexity, String preferredAgentKey,
                                String cwd, Long projectId, Long userId, String requestId,
                                Long conversationId, String branchName) {

        /** 老入口用：不告诉任务分支名（由任务自己问 git）。 */
        public CreateRequest(String title, String requirement, String taskType,
                             String complexity, String preferredAgentKey,
                             String cwd, Long projectId, Long userId, String requestId,
                             Long conversationId) {
            this(title, requirement, taskType, complexity, preferredAgentKey,
                    cwd, projectId, userId, requestId, conversationId, null);
        }

        /** Web 端入口用：没有渠道会话，也没有分支名。 */
        public CreateRequest(String title, String requirement, String taskType,
                             String complexity, String preferredAgentKey,
                             String cwd, Long projectId, Long userId, String requestId) {
            this(title, requirement, taskType, complexity, preferredAgentKey,
                    cwd, projectId, userId, requestId, null, null);
        }
    }

    /**
     * 创建任务并完成分析派发。
     *
     * <p>幂等：requestId 重复时直接返回已有任务（微信会重投同一条消息）。
     */
    @Transactional
    public HubTask create(CreateRequest req) {
        if (req.requirement() == null || req.requirement().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "需求不能为空");
        }
        // 目录在创建时就校验，不要等到排队执行了才失败。
        // 实测教训：传 /tmp/not-allowed-dir 时任务被正常创建、正常入队、正常派发，
        // 执行到一半才炸，最终 errorMessage 只写"未取得执行结果"——用户完全不知道
        // 是自己传错了目录。能在入口拦住的问题不应该留到执行期。
        if (req.cwd() != null && !req.cwd().isBlank()) {
            executionService.normalizeCwdPublic(req.cwd());
        }
        // 同一个工作区里不能同时住着两个没结束的任务。
        // 放在这里而不是 TaskController 里，理由和 requireProjectAccess 一样：
        // 微信那条链路根本不经过控制器，只在控制器里拦等于没拦。
        requireWorktreeFree(req.cwd(), null, false);
        // 派活前先确认这个项目归不归他。必须在这里（而不是只在控制器里）：
        // 微信那条链路根本不经过 TaskController。
        requireProjectAccess(req.userId(), req.projectId());
        if (req.requestId() != null && !req.requestId().isBlank()) {
            HubTask exist = taskMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<HubTask>()
                            .eq("request_id", req.requestId()));
            if (exist != null) {
                log.info("幂等命中：requestId={} 已存在任务 {}", req.requestId(), exist.getTaskNo());
                return exist;
            }
        }
        // 同一句话在窗口内已经派过，就不再开第二个任务。
        // 与上面的 requestId 幂等是两件事：那个挡的是"同一条消息被重投"，
        // 这个挡的是"人又发了一遍同样的话"——后者的 requestId 一定不同（带时间戳）。
        // 顺序很要紧：幂等必须排在前面。反过来的话，微信重投同一条消息会先被
        // 判成"重复建单"然后报错，而它本该安安静静地返回上一次那个任务。
        requireNoDuplicate(req);

        HubTask t = new HubTask();
        // 先写临时号占位，插入后按自增主键回填正式编号（内存计数器重启会重号）
        t.setTaskNo("TMP-" + UUID.randomUUID().toString().substring(0, 24));
        String title = req.title();
        if (title == null || title.isBlank()) {
            title = abbreviate(req.requirement(), 60);
        }
        t.setTitle(title);
        t.setRawRequirement(req.requirement());
        t.setTaskType(req.taskType() != null ? req.taskType() : TaskType.infer(req.requirement()));
        t.setComplexity(req.complexity() != null ? req.complexity()
                : TaskType.inferComplexity(req.requirement()));
        t.setProjectId(req.projectId());
        t.setUserId(req.userId());
        // 记下发起它的渠道会话：任务结束时靠这个字段找到该回报给谁。
        // 之前这个字段一直是 NULL（V5 建表时就留了，但没人写），
        // 所以"任务跑完了要告诉用户"这件事在数据上根本无从做起。
        t.setConversationId(req.conversationId());
        t.setStatus(TaskStatus.CREATED);
        t.setPriority(50);
        // 超时与重试次数取自「调度规则」页，读不到才退回原来的 1800 秒 / 2 次。
        // 写死在代码里的话，页面上改了不生效比没有这个页面更伤。
        int timeoutMinutes = settingReader().intValue(SettingKeys.TIMEOUT_MINUTES, 30);
        t.setTimeoutSeconds(Math.max(1, timeoutMinutes) * 60);
        t.setRetryCount(0);
        t.setMaxRetry(Math.max(0, settingReader().intValue(SettingKeys.RETRY_MAX, 2)));
        t.setRequestId(req.requestId());
        t.setVersion(0);
        // 队列上限：不是"性能保护"而是"止损"。任务堆到几十个之后，
        // 用户看到的是一个永远不动的队列，而他其实只需要知道"现在忙不过来"。
        // 让它立刻失败并说清楚，比排在那里等半小时更诚实。
        int queueMax = settingReader().intValue(SettingKeys.QUEUE_MAX, 50);
        int queued = taskMapper.countQueued();
        if (queueMax > 0 && queued >= queueMax) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "队列已满（排队中 " + queued + " 个，上限 " + queueMax
                            + "）。等前面的任务跑完再提交，或到「调度规则」调高队列上限");
        }
        try {
            taskMapper.insert(t);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 上面的"先查后插"不是原子的：并发请求会同时查不到、同时插入，
            // 只有一个能落库，其余的会撞 uk_task_request_id 唯一键。
            // 逻辑上这不算错误 —— 它们要的正是那一条已经建好的任务。
            // 之前没接这个异常，全局兜底把它变成 10002「系统内部错误」，
            // 表现就是"微信网络抖动重发一次，用户看到系统报错"。
            if (req.requestId() != null && !req.requestId().isBlank()) {
                HubTask exist = idempotencyLookup == null
                        ? null : idempotencyLookup.findByRequestId(req.requestId());
                if (exist != null) {
                    log.info("并发幂等命中：requestId={} 已有任务 {}，返回既有的", req.requestId(), exist.getTaskNo());
                    return exist;
                }
            }
            // 不是 requestId 撞的（比如 task_no 极罕见的冲突），照旧往上抛
            throw e;
        }
        String taskNo = formatTaskNo(t.getId());
        taskMapper.updateTaskNo(t.getId(), taskNo);
        // 重新读一次，让 createdAt/updatedAt 反映数据库里的真实值。
        // 为什么必须回读：created_at 有 DB 默认值，insert 时不带该字段（MyBatis-Plus
        // 默认忽略 null 字段），所以内存对象里是 null。之前就是这个原因让接口返回
        // "createdAt": null —— 页面上的"创建时间"永远是空的。
        HubTask saved = taskMapper.selectById(t.getId());
        if (saved != null) {
            t = saved;
        }
        log(t.getId(), TaskLog.TYPE_STATE, "任务已创建：" + taskNo);
        return analyze(t, req.preferredAgentKey(), req.cwd(), req.branchName());
    }

    /**
     * 分析：定类型、定复杂度、拆步骤、选 Agent、记录决策原因，然后进入队列。
     *
     * <p>没有任何可用 Agent 时直接判 FAILED 并写清原因——需求明确要求
     * "不支持的任务必须告诉用户原因，不得假装执行成功"。
     */
    @Transactional
    public HubTask analyze(HubTask t, String preferredAgentKey, String cwd) {
        return analyze(t, preferredAgentKey, cwd, null);
    }

    /**
     * 分析（带分支名）。
     *
     * @param knownBranch worktree 建好时 git 报出来的真实分支名；null 表示不知道，
     *                    由本方法自己问一次 git（问到才记，问不到记 null 不猜）
     */
    @Transactional
    public HubTask analyze(HubTask t, String preferredAgentKey, String cwd, String knownBranch) {
        transition(t, TaskStatus.ANALYZING);

        // 类型/复杂度以调用方指定为准，否则用关键词推断（可解释，不假装有智能）
        if (t.getTaskType() == null || t.getTaskType().isBlank()) {
            t.setTaskType(TaskType.infer(t.getRawRequirement()));
        }
        if (t.getComplexity() == null || t.getComplexity().isBlank()) {
            t.setComplexity(TaskType.inferComplexity(t.getRawRequirement()));
        }

        List<TaskPlanner.PlannedStep> planned =
                TaskPlanner.plan(t.getTaskType(), t.getComplexity(), t.getRawRequirement());
        for (TaskPlanner.PlannedStep p : planned) {
            TaskStep s = new TaskStep();
            s.setTaskId(t.getId());
            s.setSeq(p.seq());
            s.setTitle(p.title());
            s.setDescription(p.description());
            s.setDependsOn(p.dependsOn());
            s.setStatus(TaskStep.PENDING);
            stepMapper.insert(s);
        }

        List<AgentRegistry> agents = agentMapper.selectEnabled();
        Map<Long, List<AgentCapability>> caps = new HashMap<>();
        for (AgentRegistry a : agents) {
            caps.put(a.getId(), capabilityMapper.selectByAgentId(a.getId()));
        }
        DispatchScorer.Weights weights = DispatchScorer.Weights.from(settingReader());
        List<DispatchScorer.Candidate> ranked =
                DispatchScorer.score(agents, caps, t.getTaskType(), preferredAgentKey, weights);

        DispatchScorer.Candidate chosen = ranked.stream()
                .filter(DispatchScorer.Candidate::eligible)
                .findFirst().orElse(null);

        String summary = String.format("类型=%s(%s)，复杂度=%s(%s)，拆解 %d 步",
                TaskType.label(t.getTaskType()), t.getTaskType(),
                TaskType.complexityLabel(t.getComplexity()), t.getComplexity(),
                planned.size());
        t.setAnalysisSummary(summary);
        log(t.getId(), TaskLog.TYPE_STATE, "分析完成：" + summary);

        if (chosen == null) {
            String why = DispatchScorer.explain(ranked,
                    new DispatchScorer.Candidate(null, "-", "无可用 Agent", 0, "", false, ""),
                    preferredAgentKey, weights);
            String reason = "没有可调度的 Agent，任务未执行。\n" + why;
            t.setDispatchReason(reason);
            t.setErrorMessage("没有可调度的 Agent");
            taskMapper.updateById(t);
            log(t.getId(), TaskLog.TYPE_DECISION, reason);
            transition(t, TaskStatus.FAILED);
            return t;
        }

        String dispatchReason = DispatchScorer.explain(ranked, chosen, preferredAgentKey, weights);
        t.setDispatchReason(dispatchReason);
        t.setPrimaryAgentId(chosen.agentId());
        t.setWorktreePath(cwd);
        // 分支名只能问 git，不能按任务号猜。
        //
        // 修复前这里写的是 "hub/" + taskNo.toLowerCase().replace("task-", "task-")：
        // 那个 replace 把 "task-" 换成 "task-"，是个空操作（作者想改前缀却没改），
        // 而 worktree 实际建出来的分支是 task/<slug>。于是库里记的 hub/task-10106
        // 在仓库里根本不存在 —— 页面把它显示给用户，用户 git checkout 过去只会得到
        // "pathspec did not match"。这是个"看起来有、用起来没有"的字段。
        //
        // 现在：调用方（建 worktree 的那一侧）知道真实分支就直接传进来；
        // 不知道就问一次 git；问不到就记 null。宁可显示"未知"，不显示假值。
        String branch = knownBranch != null && !knownBranch.isBlank()
                ? knownBranch.trim()
                : com.aihub.common.GitInfo.branchOf(cwd);
        t.setBranchName(branch);
        taskMapper.updateById(t);
        log(t.getId(), TaskLog.TYPE_DECISION, dispatchReason);

        TaskAgent ta = new TaskAgent();
        ta.setTaskId(t.getId());
        ta.setAgentId(chosen.agentId());
        ta.setRole(TaskAgent.ROLE_PRIMARY);
        ta.setScore((int) Math.round(chosen.score()));
        ta.setScoreDetail(truncate(chosen.detail(), 990));
        ta.setStatus(TaskAgent.STATUS_ASSIGNED);
        taskAgentMapper.insert(ta);

        // 中等以上任务安排复核者：取次优候选，且不能与主 Agent 同一个
        if (!TaskType.SIMPLE.equals(t.getComplexity())) {
            ranked.stream()
                    .filter(DispatchScorer.Candidate::eligible)
                    .filter(c -> !c.agentId().equals(chosen.agentId()))
                    .findFirst()
                    .ifPresent(reviewer -> {
                        TaskAgent rv = new TaskAgent();
                        rv.setTaskId(t.getId());
                        rv.setAgentId(reviewer.agentId());
                        rv.setRole(TaskAgent.ROLE_REVIEWER);
                        rv.setScore((int) Math.round(reviewer.score()));
                        rv.setScoreDetail(truncate(reviewer.detail(), 990));
                        rv.setStatus(TaskAgent.STATUS_ASSIGNED);
                        taskAgentMapper.insert(rv);
                        t.setCollaboratorAgentIds(String.valueOf(reviewer.agentId()));
                        taskMapper.updateById(t);
                        log(t.getId(), TaskLog.TYPE_DECISION, "复核者：" + reviewer.displayName()
                                + "（" + reviewer.agentKey() + "），得分 " + reviewer.score());
                    });
        }

        transition(t, TaskStatus.QUEUED);
        return t;
    }

    // ---------------- 查询 ----------------

    public HubTask getByNo(String taskNo) {
        HubTask t = taskMapper.selectByNo(taskNo);
        if (t == null) {
            throw new BusinessException(ErrorCode.TASK_NOT_FOUND);
        }
        return t;
    }

    public List<HubTask> list(String status, int limit) {
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return taskMapper.selectRecent(limit);
        }
        return taskMapper.selectByStatus(status, limit);
    }

    /**
     * 某人能看到的任务。
     *
     * <p><b>过滤必须下推到 SQL</b>：先在内存里 {@code filter} 再 {@code limit}
     * 等于"从全团队最近 N 条里挑出我的"，一个刚加入的成员打开任务列表会是空的，
     * 而库里明明有他昨天跑的任务 —— 这个现象实测复现过（limit=5 时新成员一条都看不到）。
     *
     * @param userId     看任务的人；null 表示无登录态（/v1 共享口令、定时任务），按全量返回
     * @param viewAll    是否看全量（团队长 / 管理员为 true）
     * @param onlyMine   既不 viewAll 也不是团队长时，只看自己发起的
     */
    public List<HubTask> list(String status, int limit, Long userId, boolean viewAll) {
        boolean all = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status);
        // userId 为 null 时不裁剪：调用方是无登录态的入口，它本来就代表整个中枢
        if (userId == null || viewAll) {
            return list(status, limit);
        }
        // 未绑定账号的历史任务（user_id 为 NULL）对所有人都可见 ——
        // 那些是接入身份绑定之前产生的，藏起来会让"以前的任务去哪了"无从回答
        if (all) {
            return taskMapper.selectRecentForUser(userId, limit);
        }
        return taskMapper.selectByStatusForUser(status, userId, limit);
    }

    /**
     * 给"一个具体的人"看的任务列表，<b>{@code userId == null} 表示没绑账号的人</b>。
     *
     * <p><b>为什么不能复用 {@link #list(String, int, Long, boolean)}</b>：那个方法里
     * {@code userId == null} 的语义是"无登录态的入口，代表整个中枢"，返回全量 ——
     * 对 {@code /v1} 共享口令和定时任务是合理的。但微信侧不一样：一条没绑系统账号的
     * 微信背后是一个具体的人（白名单里的某个微信号），他只能看 {@code user_id IS NULL}
     * 的历史任务，不能看全团队。
     *
     * <p>同一个 null 在两个入口代表两件相反的事，所以这里必须是独立方法，
     * 而不是给旧方法加个 boolean 开关 —— 加开关的话，调用点写错一个字母
     * 就是越权，而且代码看上去还是一样。
     *
     * <p>体检报告 S3 就是这条：{@code ChannelTaskRouter.answerQuery} 直接调
     * {@code taskService.list(null, 5)}，任何白名单用户问一句"任务怎么样"，
     * 看到的都是所有人的任务标题。
     */
    public List<HubTask> listForViewer(String status, int limit, Long userId, boolean viewAll) {
        boolean all = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status);
        if (userId == null) {
            // 没绑账号：只能看到账号绑定之前的历史任务
            return all ? taskMapper.selectRecentUnbound(limit)
                    : taskMapper.selectByStatusUnbound(status, limit);
        }
        if (viewAll) {
            return list(status, limit);
        }
        return all ? taskMapper.selectRecentForUser(userId, limit)
                : taskMapper.selectByStatusForUser(status, userId, limit);
    }

    /**
     * 某个项目最近的任务，口径与 {@link #listForViewer} 一致。
     *
     * <p><b>为什么不直接查全项目</b>：能被问"这个项目最近怎么样"的人，
     * 不一定有看全团队任务的权限。可见性判据只该有一份，所以这里复用的
     * 是同一套 {@code user_id} 条件，只是多挂了 project_id。
     *
     * <p><b>{@code userId == null} 的语义照旧是"没绑系统账号的人"</b>
     * （见 {@link #listForViewer} 的说明），只看 {@code user_id IS NULL} 的历史任务。
     *
     * @param projectId 项目；null 时退回全局视角
     */
    public List<HubTask> listForProject(Long projectId, int limit, Long userId) {
        if (projectId == null) {
            return listForViewer(null, limit, userId, false);
        }
        if (userId == null) {
            return taskMapper.selectByProjectUnbound(projectId, limit);
        }
        return taskMapper.selectByProjectForUser(projectId, userId, limit);
    }

    /**
     * 与 {@link #listForViewer} 同一口径的汇总。
     *
     * <p>为什么要有它：微信里回答"进度怎么样"如果拿全团队的数字，
     * 数字本身没错但答的不是他问的问题 —— 他问的是"我的活"。而任务列表页的
     * 顶部汇总刻意是全团队的（那回答的是"系统忙不忙"），两者不能混用。
     */
    public Map<String, Object> summaryForViewer(Long userId, boolean viewAll) {
        List<Map<String, Object>> rows;
        int running;
        int today;
        if (userId == null) {
            rows = taskMapper.countByStatusUnbound();
            running = taskMapper.countRunningUnbound();
            today = taskMapper.countTodayUnbound();
        } else if (viewAll) {
            rows = taskMapper.countByStatus();
            running = taskMapper.countRunning();
            today = taskMapper.countToday();
        } else {
            rows = taskMapper.countByStatusForUser(userId);
            running = taskMapper.countRunningForUser(userId);
            today = taskMapper.countTodayForUser(userId);
        }
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of(TaskStatus.CREATED, TaskStatus.ANALYZING, TaskStatus.WAITING_APPROVAL,
                TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.VERIFYING, TaskStatus.SUCCESS,
                TaskStatus.FAILED, TaskStatus.CANCELLED, TaskStatus.PAUSED)) {
            byStatus.put(s, 0);
        }
        for (Map<String, Object> row : rows) {
            Object st = row.get("status");
            Object c = row.get("c");
            if (st != null && c instanceof Number n) {
                byStatus.put(String.valueOf(st), n.intValue());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("byStatus", byStatus);
        m.put("running", running);
        m.put("today", today);
        m.put("total", byStatus.values().stream().mapToInt(Integer::intValue).sum());
        return m;
    }

    /**
     * 这个人能不能操作这个任务。
     *
     * <p>与 {@code TaskController.requireVisible} 的口径一致：团队长能操作全部，
     * 普通成员只能操作自己发起的，未绑定账号的历史任务对所有人开放。
     *
     * <p>放在 hub-task 而不是只留在控制器里：微信侧的"取消 TASK-10001"走的是
     * 完全另一条入口，控制器上判一次挡不住它 —— 体检报告 S3 的同类问题。
     */
    public boolean canOperate(String taskNo, Long userId, boolean viewAll) {
        if (taskNo == null || taskNo.isBlank()) {
            return false;
        }
        if (userId == null || viewAll) {
            return taskMapper.selectByNo(taskNo) != null;
        }
        return taskMapper.countVisibleByNo(taskNo, userId) > 0;
    }

    public List<TaskStep> steps(Long taskId) {
        return stepMapper.selectByTask(taskId);
    }

    public List<TaskAgent> agents(Long taskId) {
        return taskAgentMapper.selectByTask(taskId);
    }

    public List<TaskLog> logs(Long taskId, int limit) {
        return logMapper.selectByTask(taskId, limit);
    }

    public Map<String, Object> summary() {
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of(TaskStatus.CREATED, TaskStatus.ANALYZING, TaskStatus.WAITING_APPROVAL,
                TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.VERIFYING, TaskStatus.SUCCESS,
                TaskStatus.FAILED, TaskStatus.CANCELLED, TaskStatus.PAUSED)) {
            byStatus.put(s, 0);
        }
        for (Map<String, Object> row : taskMapper.countByStatus()) {
            Object st = row.get("status");
            Object c = row.get("c");
            if (st != null && c instanceof Number n) {
                byStatus.put(String.valueOf(st), n.intValue());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("byStatus", byStatus);
        m.put("running", taskMapper.countRunning());
        m.put("today", taskMapper.countToday());
        m.put("total", byStatus.values().stream().mapToInt(Integer::intValue).sum());
        return m;
    }

    // ---------------- 操作 ----------------

    public HubTask cancel(String taskNo) {
        HubTask t = getByNo(taskNo);
        if (TaskStatus.terminal(t.getStatus())) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "任务已是终态（" + TaskStatus.label(t.getStatus()) + "），无法取消");
        }
        // 先真的叫停，再改状态。
        //
        // 顺序反了就只是"账面上取消了"：TaskDispatcher 只在两个步骤之间回头看
        // 状态，而一个步骤（一次 ACP run）可能跑半小时 —— 这半小时里 Agent 还在
        // 改文件、mvn 还在编译，用户却已经看到「已取消」。等它自己跑完才发现
        // 改动是真的落盘了，那是最容易被当成"系统骗人"的时刻。
        int stopped = interruptRunning(t);
        transition(t, TaskStatus.CANCELLED);
        // 参战记录也要收尾。原先这里只改了 hub_task，task_agent 里那几条
        // 永远停在 ASSIGNED/RUNNING —— 任务详情页显示"执行中"，而任务已经取消了。
        // 记 CANCELLED 而不是 FAILED：用户主动取消不是谁失败，事后统计成功率时
        // 混进 FAILED 会让某个 Agent 的成功率无故下降。
        int closed = closeParticipants(t.getId(), TaskAgent.STATUS_CANCELLED);
        log(t.getId(), TaskLog.TYPE_STATE, "任务已取消"
                + (stopped > 0 ? "，已向 " + stopped + " 个正在跑的 Agent 发出中止" : "")
                + (closed > 0 ? "，同时收尾 " + closed + " 条参战记录" : ""));
        return t;
    }

    /**
     * 给这个任务正在跑的 ACP 执行发 session/cancel，返回发出去了几个。
     *
     * <p><b>不抛异常</b>：叫不停也不能挡住"把任务标成已取消"。反过来更糟 ——
     * 用户点了取消，页面上却因为打断失败而还是「执行中」，他只能再点一次。
     * 叫不停这件事写进日志和任务日志，让人能看见"Agent 可能还在跑"。
     */
    private int interruptRunning(HubTask t) {
        if (executionService == null) {
            return 0;
        }
        int n = 0;
        List<Long> runIds;
        try {
            runIds = executionService.runningRunIdsOf(t.getId());
        } catch (RuntimeException e) {
            log.warn("查询任务 {} 正在跑的执行失败：{}", t.getTaskNo(), e.getMessage());
            return 0;
        }
        for (Long runId : runIds) {
            try {
                executionService.cancel(runId);
                n++;
            } catch (RuntimeException e) {
                // 「执行已结束」是最常见的：查完到发之间它自己跑完了，这不算问题。
                log.info("任务 {} 的执行 {} 未能中止（可能已经结束）：{}",
                        t.getTaskNo(), runId, e.getMessage());
                log(t.getId(), TaskLog.TYPE_STATE,
                        "有一个正在跑的执行没能中止（可能刚好结束）：" + e.getMessage());
            }
        }
        return n;
    }

    /**
     * 把还挂着（ASSIGNED/RUNNING）的参战记录统一收尾，返回改动的条数。
     *
     * <p>用 {@code selectByTask} + 逐条 {@code updateStatus} 而不是一条 UPDATE ... WHERE IN，
     * 是为了能记下到底收尾了几条写进日志；这张表一个任务最多三四行，逐条不慢。
     *
     * <p><b>顺带关掉这些记录名下的 ACP 会话</b>。任务进终态了，会话留着没有任何用处，
     * 而它是有代价的：一条 ACTIVE 会话会让闲置进程回收器认为"这个 Agent 还有活"，
     * 于是子进程永远不释放。实机查过一次，124 条会话的 {@code closed_at} 全都等于
     * 上一次 Hub 启动的时刻 —— 它们不是正常收尾关的，是重启时批量清掉的。
     *
     * <p>关会话不看参战记录的<b>当前</b>状态：成功路径上主执行者已经被置成 DONE 了，
     * 但它的会话同样要关。只认 {@code session_id} 有没有值。
     */
    public int closeParticipants(Long taskId, String toStatus) {
        if (taskId == null) {
            return 0;
        }
        int closed = 0;
        List<TaskAgent> all = taskAgentMapper.selectByTask(taskId);
        for (TaskAgent ta : all) {
            String s = ta.getStatus();
            if (TaskAgent.STATUS_ASSIGNED.equals(s) || TaskAgent.STATUS_RUNNING.equals(s)) {
                taskAgentMapper.updateStatus(ta.getId(), toStatus);
                closed++;
            }
        }
        closeSessionsOf(all);
        return closed;
    }

    /**
     * 关掉这些参战记录名下的会话。包内可见，便于单测直接调。
     *
     * <p><b>尽力而为</b>：单条关不掉只记日志，不影响任务收尾。会话关不掉的最坏后果
     * 是它多活一会儿 —— 闲置回收器还会再来一次，而"任务已经成功但收尾抛异常"
     * 会让调用方把整个任务判成失败，那才是真事故。
     *
     * <p><b>只关得掉"最后一次"</b>：{@code hub_task_agent.session_id} 每次
     * {@code executeStep} 都会被新会话覆盖（一个任务多步骤就是多个会话），
     * 前面几步的会话在这里已经找不到 id 了。那些靠
     * {@code SessionReaper} 的闲置回收兜底 —— 这也是回收器必须存在的理由。
     */
    void closeSessionsOf(List<TaskAgent> participants) {
        if (participants == null || participants.isEmpty()) {
            return;
        }
        for (TaskAgent ta : participants) {
            if (ta.getSessionId() == null) {
                continue;
            }
            try {
                executionService.closeSessionById(ta.getSessionId());
            } catch (RuntimeException e) {
                log.warn("任务 {} 收尾时关闭会话 {} 失败（不影响收尾）：{}",
                        ta.getTaskId(), ta.getSessionId(), e.getMessage());
            }
        }
    }

    public HubTask pause(String taskNo) {
        HubTask t = getByNo(taskNo);
        if (!TaskStatus.RUNNING.equals(t.getStatus()) && !TaskStatus.QUEUED.equals(t.getStatus())) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "只有排队中或执行中的任务可以暂停，当前为" + TaskStatus.label(t.getStatus()));
        }
        // 暂停也要真的停下来。不打断的话，"暂停"只是把状态改成 PAUSED，
        // Agent 照样把手上那一步跑完、照样改文件 —— 用户看到的是「已暂停」，
        // 过一会儿又发现工作区多了一堆改动。
        int stopped = interruptRunning(t);
        transition(t, TaskStatus.PAUSED);
        log(t.getId(), TaskLog.TYPE_STATE, "任务已暂停（进度保留，恢复后从当前步骤继续）"
                + (stopped > 0 ? "；已向 " + stopped + " 个正在跑的 Agent 发出中止" : ""));
        return t;
    }

    public HubTask resume(String taskNo) {
        HubTask t = getByNo(taskNo);
        if (!TaskStatus.PAUSED.equals(t.getStatus())) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID, "只有已暂停的任务可以恢复");
        }
        transition(t, TaskStatus.QUEUED);
        log(t.getId(), TaskLog.TYPE_STATE, "任务已恢复，重新入队");
        return t;
    }

    /** 重试：失败/取消的任务放回队列；已成功的不许重试（避免覆盖已验证的结果）。 */
    public HubTask retry(String taskNo) {
        HubTask t = getByNo(taskNo);
        if (!TaskStatus.retryable(t.getStatus())) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    TaskStatus.SUCCESS.equals(t.getStatus()) ? "已成功的任务不允许重试"
                            : TaskStatus.CANCELLED.equals(t.getStatus()) ? "已取消的任务不允许重试，请新建任务"
                            : "只有失败的任务可以重试，当前是" + TaskStatus.label(t.getStatus()));
        }
        // 重试复用的是上一次那个工作区，所以要先确认它没被别人占走。
        // 这一条是"三个任务共用一个目录"的另一半：光拦新建任务挡不住老数据，
        // 也挡不住"任务 A 失败后目录被任务 B 接管，A 又被人点重试"。
        // 必须排在 bumpRetry 之前 —— 反过来的话检查没过也已经把重试次数加了，
        // 用户改完占用再点一次，会看到"第 2 次尝试"却一次都没跑过。
        requireWorktreeFree(t.getWorktreePath(), t.getId(), true);
        taskMapper.bumpRetry(t.getId());
        // bumpRetry 是 SQL 自增（retry_count = retry_count + 1），只改了库没改内存对象。
        // 不回填的话日志里永远写"第 1 次尝试"，重试三次和重试一次看起来一样。
        t.setRetryCount(t.getRetryCount() == null ? 1 : t.getRetryCount() + 1);
        // 失败的步骤重置为 PENDING，已成功的不动（只重做没成的那几步）
        List<TaskStep> steps = stepMapper.selectByTask(t.getId());
        boolean allDone = !steps.isEmpty()
                && steps.stream().allMatch(s -> TaskStep.SUCCESS.equals(s.getStatus()));
        // 所有步骤都成功却失败了 —— 只可能是卡在验收（mvn compile 挂了）。
        // 这种情况必须把步骤也重置重做，否则重试会跳过全部步骤直奔验收、
        // 拿同一份没修过的代码再编译一次，失败得一模一样。
        // 这不是推测：端到端实测"编译失败→点重试"，21 毫秒内又失败一次，
        // 自动换将换了个 Agent 却什么都没跑。
        boolean redoAll = allDone;
        for (TaskStep s : steps) {
            if (redoAll || !TaskStep.SUCCESS.equals(s.getStatus())) {
                stepMapper.updateStatus(s.getId(), TaskStep.PENDING);
            }
        }
        // 复核者必须放回 ASSIGNED，否则重试会把复核整个绕过。
        // 实测 TASK-10120：第一轮复核判定"有问题"→失败→自动换将重试→
        // 第二轮编译测试都过，但日志写"复核者上一次已经执行过（状态 RUNNING），
        // 本轮不重复复核"，任务照样成功。那句"有问题"等于没说过。
        // 复核者不换人（换的是主执行 Agent），同一个人可以再检查一次新改动。
        int reviewers = taskAgentMapper.resetRoleStatus(t.getId(),
                TaskAgent.ROLE_REVIEWER, TaskAgent.STATUS_ASSIGNED);
        // 上一轮的错误信息必须清掉，否则重试成功后界面上一个"成功"的任务
        // 还挂着"Hub 重启导致执行中断"的红字。updateById 传 null 无效（NOT_NULL 策略），
        // 只能走显式 SQL。
        taskMapper.clearError(t.getId());
        t.setErrorMessage(null);
        // 上一轮的合并结果同理必须清掉：合并记的是"这次交付合到哪了"，
        // 而重试会产生一份新的提交、走一次新的合并。留着旧值会让人看到
        // 一个"合并失败"的红字停在一个其实已经成功合进去的任务上。
        taskMapper.clearMergeResult(t.getId());
        t.setMergeStatus(null);
        t.setMergeSha(null);
        t.setMergeNote(null);
        t.setMergedAt(null);
        transition(t, TaskStatus.QUEUED);
        log(t.getId(), TaskLog.TYPE_STATE, "任务已重新入队（第 " + t.getRetryCount() + " 次尝试）"
                + (redoAll ? "；上次卡在验收阶段，本次所有步骤重做" : "")
                + (reviewers > 0 ? "；复核者已重置，本次会重新复核" : ""));
        return t;
    }

    /**
     * 重试前换一个主执行 Agent。
     *
     * <p><b>为什么需要这一步</b>：同一个 Agent 在同一个工作区重跑同一个 prompt，
     * 大概率得到同样的结果 —— 尤其当失败原因是"这个模型搞不定这类任务"时，
     * 反复重试只是在烧时间。设置项写的也是"失败后自动换一个 Agent 重试"。
     *
     * <p>规则：按当前配置重新打一次分，跳过已经试过的 Agent，取次优可用者。
     * 没有别的候选就保持原 Agent（换不了不能导致任务卡死）。
     *
     * @return 换成了哪个 Agent；没换返回 null
     */
    @Transactional
    public AgentRegistry switchToUntriedAgent(HubTask t) {
        if (t == null || t.getPrimaryAgentId() == null) {
            return null;
        }
        List<AgentRegistry> agents = agentMapper.selectEnabled();
        Map<Long, List<AgentCapability>> caps = new HashMap<>();
        for (AgentRegistry a : agents) {
            caps.put(a.getId(), capabilityMapper.selectByAgentId(a.getId()));
        }
        DispatchScorer.Weights weights = DispatchScorer.Weights.from(settingReader());
        List<DispatchScorer.Candidate> ranked =
                DispatchScorer.score(agents, caps, t.getTaskType(), null, weights);

        // 已经在这条任务上失败过的 Agent 不再选 —— 判重依据是 hub_task_agent 里
        // 该任务的参与者记录，而不是"当前主 Agent"一个，否则换过一次之后再换
        // 可能又换回第一个失败的。
        java.util.Set<Long> tried = new java.util.HashSet<>();
        for (TaskAgent ta : taskAgentMapper.selectByTask(t.getId())) {
            if (TaskAgent.STATUS_FAILED.equals(ta.getStatus())) {
                tried.add(ta.getAgentId());
            }
        }
        tried.add(t.getPrimaryAgentId());

        DispatchScorer.Candidate next = ranked.stream()
                .filter(DispatchScorer.Candidate::eligible)
                .filter(c -> !tried.contains(c.agentId()))
                .findFirst().orElse(null);
        if (next == null) {
            log.info("任务 {} 没有其它可用 Agent，保持原 Agent 重试", t.getTaskNo());
            return null;
        }

        AgentRegistry agent = agentMapper.selectById(next.agentId());
        if (agent == null) {
            return null;
        }
        t.setPrimaryAgentId(agent.getId());
        // 只改这一个字段。用 updateById 会把内存里的旧状态整行写回，
        // 覆盖掉刚写入的 FAILED（详见 HubTaskMapper.updatePrimaryAgent 的注释）。
        taskMapper.updatePrimaryAgent(t.getId(), agent.getId());

        TaskAgent ta = new TaskAgent();
        ta.setTaskId(t.getId());
        ta.setAgentId(agent.getId());
        ta.setRole(TaskAgent.ROLE_PRIMARY);
        ta.setScore((int) Math.round(next.score()));
        ta.setScoreDetail(truncate("换将重试：" + next.detail(), 990));
        ta.setStatus(TaskAgent.STATUS_ASSIGNED);
        taskAgentMapper.insert(ta);

        log(t.getId(), TaskLog.TYPE_DECISION,
                "自动重试换将：" + agent.getDisplayName() + "（" + agent.getAgentKey()
                        + "），得分 " + next.score() + "。原 Agent 本轮已失败，换一个再试");
        return agent;
    }

    /** 状态迁移，非法迁移直接抛错而不是静默改库。 */
    public void transition(HubTask t, String to) {
        String from = TaskStatus.normalize(t.getStatus());
        if (!TaskStatus.canTransition(from, to)) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "非法状态迁移：" + TaskStatus.label(from) + " → " + TaskStatus.label(to));
        }
        int n = taskMapper.transition(t.getId(), from, to);
        if (n == 0) {
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID,
                    "任务状态已被其它操作改变，请刷新后重试");
        }
        t.setStatus(to);
        if (TaskStatus.terminal(to)) {
            // 进终态就把 finished_at 补上 —— 不管从哪条路进来的。
            //
            // 为什么挪到这里：原来只有 TaskDispatcher 的两条路径自己 setFinishedAt，
            // 人工取消（cancel）和"没有可调度的 Agent"这两条都没设。
            // 后果不是"少一个时间戳"：回收器的候选集按 finished_at 筛
            // （worktree_cleaned_at IS NULL AND finished_at IS NOT NULL AND finished_at < ?），
            // finished_at 为 NULL 的行永远进不了候选集，它的 worktree 就永远回收不掉。
            // 实测就是这样留下两条：TASK-10012（FAILED）与 TASK-10020（CANCELLED），
            // 目录早就不在了，记录还挂着。
            //
            // 用条件 SQL 而不是 updateById：后者会把内存里这份可能已经过期的其他字段
            // 整行写回去，覆盖掉刚刚 transition 成功写入的 status。
            //
            // 只在原来为 null 时补：FAILED 经重试后再次进终态是常态，
            // 那条路上第一次的时间没有意义，后来那次才有。
            if (t.getFinishedAt() == null) {
                t.setFinishedAt(java.time.LocalDateTime.now());
                taskMapper.markFinished(t.getId(), t.getFinishedAt());
            }
            // 挂着的待审批单一起作废。
            //
            // 不做这一步的后果不是"多几行脏数据"：TASK-10112 已经 SUCCESS 了，
            // 那 6 张 PENDING 单还在，点「批准」会走 TaskDispatcher.onApprovalDecided ——
            // 按单号找不到还能被唤醒的任务，直接 return；而单子已经被标成 APPROVED。
            // 界面显示"已批准"、任务毫无变化，人只会以为系统坏了。
            //
            // 放在 transition 里而不是每个调用点各写一遍：收尾路径有四条
            // （正常完成、无可用 Agent、重试耗尽、人工取消），漏掉任何一条都会留下死单。
            try {
                approvalCloser().cancelPendingForTask(t.getId(),
                        // label() 本身就带"已"（「已完成」「已取消」「已失败」），
                        // 外面再拼一个就成了「任务已已取消」—— 实测真这么显示过。
                        "任务" + TaskStatus.label(to) + "，这张单不用再批了");
            } catch (RuntimeException e) {
                // 作废失败不能让状态迁移回滚：任务已经走到终态这件事是既成事实，
                // 为了几张单把它拽回去反而是更大的问题。
                log(t.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "作废挂起的审批单失败：" + e.getMessage());
            }
        }
    }

    public void log(Long taskId, String type, String content) {
        TaskLog l = new TaskLog();
        l.setTaskId(taskId);
        l.setLogType(type);
        l.setLevel(TaskLog.LEVEL_INFO);
        l.setContent(truncate(content, 8000));
        logMapper.insert(l);
    }

    public void log(Long taskId, String type, String level, String content) {
        TaskLog l = new TaskLog();
        l.setTaskId(taskId);
        l.setLogType(type);
        l.setLevel(level);
        l.setContent(truncate(content, 8000));
        logMapper.insert(l);
    }

    /** 与 agent_run 同样的编号策略：主键推导，重启/并发都不重号。 */
    private static String formatTaskNo(Long id) {
        return "TASK-" + (10000 + id);
    }

    private static String abbreviate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…";
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…(已截断)";
    }

    /** 供 Dispatcher 复用的能力查询。 */
    public Map<Long, List<AgentCapability>> capabilitiesOfAll() {
        Map<Long, List<AgentCapability>> caps = new HashMap<>();
        List<AgentRegistry> agents = new ArrayList<>(agentMapper.selectEnabled());
        for (AgentRegistry a : agents) {
            caps.put(a.getId(), capabilityMapper.selectByAgentId(a.getId()));
        }
        return caps;
    }
}
