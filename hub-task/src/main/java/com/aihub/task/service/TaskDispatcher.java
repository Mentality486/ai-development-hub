package com.aihub.task.service;

import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.agent.runtime.WorkspaceGuard;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskAgent;
import com.aihub.task.entity.TaskLog;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.entity.TaskStep;
import com.aihub.task.entity.TaskType;
import com.aihub.task.dispatch.ReviewPlanner;
import com.aihub.task.event.TaskOutcomeEvent;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
import com.aihub.task.workflow.VerifyResult;
import com.aihub.task.workflow.WorkflowContext;
import com.aihub.task.workflow.WorkflowEngine;
import com.aihub.task.workflow.WorkflowRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 任务执行调度器。
 *
 * <p>职责：从队列取任务 → 按步骤逐个执行 → 每步跑一次真实 Agent → 编译验收 → 定终态。
 *
 * <p>三个刻意的设计：
 * <ol>
 *   <li><b>一次只推进一个步骤</b>：步骤之间有依赖，前一步失败就不该盲跑下一步。
 *   <li><b>步骤成功 ≠ 任务成功</b>：最后必须过编译这一关（需求"Agent 说完成不算完成"）。
 *   <li><b>内存里记 inFlight</b>：防止定时器与手动触发同时把同一任务领两次
 *       （数据库状态迁移是第二道防线，但让线程根本不要起来更省事）。
 * </ol>
 */
@Service
public class TaskDispatcher {

    private static final Logger log = LoggerFactory.getLogger(TaskDispatcher.class);

    private final HubTaskMapper taskMapper;
    private final TaskStepMapper stepMapper;
    private final TaskAgentMapper taskAgentMapper;
    private final AgentRegistryMapper agentMapper;
    private final AgentRunMapper runMapper;
    private final AgentExecutionService executionService;
    private final TaskService taskService;
    /** 取项目配置的构建/测试命令，验收时用项目自己的规矩而不是猜。 */
    private final HubProjectMapper projectMapper;
    /** 任务到终态时广播，供渠道（微信）回报给发起人。 */
    private final ApplicationEventPublisher events;

    /**
     * 交付物抓取（改动清单、diff 全文、本地提交）。
     *
     * <p>用 {@code ObjectProvider}：{@code TaskDispatcherSwitchTest} 等单测手工 new
     * 调度器时不带它，此时交付物环节整体跳过 —— 抓不到成果不该让任务失败，
     * 任务成败由编译测试判定。
     */
    private final org.springframework.beans.factory.ObjectProvider<TaskDeliveryService>
            deliveryServiceProvider;

    @Value("${hub.task.enabled:true}")
    private boolean enabled;

    @Value("${hub.task.poll-interval-ms:5000}")
    private long pollIntervalMs;

    @Value("${hub.task.step-timeout-ms:1800000}")
    private long stepTimeoutMs;

    /**
     * 同时最多跑几个任务。
     *
     * <p>修复前这里是 {@code Executors.newCachedThreadPool()}（无界）：每 5 秒取一条队列任务，
     * 取到就开一个线程，于是"同时跑几个"完全取决于队列里堆了多少条 ——
     * 一次性灌进来 20 条就真的会起 20 个线程、20 条 ACP 会话、20 份 mvn 编译。
     * 机器不是无限的，Agent 的 maxConcurrency 也不是白写的。
     *
     * <p>8 是默认值：一台开发机能同时扛住的编译/AI 会话大致在这个量级，
     * 再多只是把 CPU 和内存切成更薄的片，每个任务都变慢，谁都不先做完。
     */
    @Value("${hub.task.max-workers:8}")
    private int maxWorkers;

    /** 正在跑的任务 id，防止重复领取 */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    /**
     * 本调度器此刻正为每个 Agent 跑着几个任务。
     *
     * <p><b>为什么光看数据库不够</b>：并发上限的正经判定在
     * {@code AgentExecutionService.createSession}（{@code countBusyByAgent >= safeMax}
     * 就抛 AGENT_BUSY），而那要等会话真正建起来才看得见。同一轮里连着派两条给一个
     * 只有一格容量的 Agent，两次预检都会看到"当前 0 个忙碌"，都会放行 ——
     * 第二条必然撞墙、退回队列、5 秒后再来一遍。用户看到的是队列空转，
     * 日志里是那句"退回队列等待"反复刷。
     *
     * <p><b>为什么不直接和数据库的忙碌数相加</b>：会话建起来之后它同时出现在两边，
     * 相加就是 2，一个只有一格容量的 Agent 会立刻被自己算成"超载"，
     * 于是它一跑起来就再也领不到第二条 —— 上限被悄悄砍成 1。所以取 {@code max}：
     * 两边各自都只是"至少这么多"，多的那一份才是真实负载。
     */
    private final Map<Long, Integer> agentLoad = new ConcurrentHashMap<>();

    /**
     * 真正干活的线程池：**有界**，且延迟创建。
     *
     * <p><b>为什么延迟创建</b>：{@code maxWorkers} 是 {@code @Value} 注入的，
     * 字段初始化那一刻它还是 0。在这里直接 new 会得到一个容量为 1 的池，
     * 配置写多少都没用 —— 而且症状极其隐蔽：系统能跑，只是一次只能跑一个任务。
     *
     * <p><b>为什么用 {@link SynchronousQueue} 而不是无界队列</b>：池满了要立刻表现为
     * {@link RejectedExecutionException}，而不是悄悄进队列 ——进去之后任务仍算
     * {@code inFlight}，但没人知道它其实还没开始，并发统计和看板数字同时失真。
     * 拒绝之后任务保持 QUEUED，下一轮轮询会再取到它，不丢也不假跑。
     */
    private volatile ThreadPoolExecutor workers;

    private ThreadPoolExecutor workers() {
        ThreadPoolExecutor pool = workers;
        if (pool == null) {
            synchronized (this) {
                pool = workers;
                if (pool == null) {
                    int n = Math.max(1, maxWorkers);
                    pool = new ThreadPoolExecutor(n, n, 60L, TimeUnit.SECONDS,
                            new SynchronousQueue<>(),
                            r -> {
                                Thread t = new Thread(r, "task-dispatch");
                                t.setDaemon(true);
                                return t;
                            },
                            new ThreadPoolExecutor.AbortPolicy());
                    workers = pool;
                }
            }
        }
        return pool;
    }

    private final AtomicBoolean polling = new AtomicBoolean(false);

    /**
     * 一轮轮询最多看多少条排队任务。
     *
     * <p>跳过的下轮还会被取到，所以这个数只影响"一次能越过多少个跑不了的任务"，
     * 不影响正确性。
     */
    private static final int SCAN_BATCH = 20;

    /**
     * 调度规则配置来源。可选：读不到就用配置文件里的 {@code hub.task.step-timeout-ms}。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
            settingReaderProvider;

    /**
     * 验收策略注册表。
     *
     * <p>用 {@code ObjectProvider} 而不是直接注入：调度器在不少单测里被手工 new 出来，
     * 直接注入会让那些测试全都要多传一个构造参数。验收引擎只影响"怎么验"，
     * 拿不到时的行为必须仍然可用（见 {@link #verify} 里的空判断）。
     */
    private final org.springframework.beans.factory.ObjectProvider<WorkflowRegistry> workflowRegistryProvider;

    /**
     * 查审批单状态用。
     *
     * <p>审批单住在 hub-approval，而 hub-approval 已经依赖 hub-agent；
     * 让 hub-task 直接依赖 hub-approval 会把依赖图连成环，所以走 hub-common 的窄接口。
     * 拿不到实现时（单测）一律当"查不到"，任务继续等，不会误判。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.ApprovalDesk>
            approvalDeskProvider;

    /**
     * 记忆写入（任务层与 Agent 层）。
     *
     * <p>用 {@code ObjectProvider}：记忆实现住在 hub-memory，而 hub-memory 只依赖
     * hub-common —— 让 hub-task 直接依赖 hub-memory 会把依赖图连成环。单测里拿不到
     * 实现时这两层就不写，任务的终态判定完全不受影响。
     *
     * <p><b>为什么任务也要写记忆</b>：修复前 {@code hub_memory} 里五层只有用户层有写入方，
     * 任务层恒为 0 条。可"这个任务是怎么做的、改了哪些文件、复核怎么看"恰恰是最该被
     * 下一次任务参考的东西 —— 没有它，每个任务都是从零开始，重复踩同一个坑。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.MemoryWriter>
            memoryWriterProvider;

    /**
     * git 侧的能力（清理工作区、把改动合并回默认分支）。
     *
     * <p>和 {@code WorktreeRecycler} 用同一个窄接口 {@code WorktreeRemover}：
     * 实现住在 hub-runtime，而 hub-task 不能依赖 hub-runtime（那会成环）。
     * 单测里拿不到实现时返回 {@code SKIPPED} —— 不合并，也不假装合并了。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.WorktreeRemover>
            worktreeRemoverProvider;

    @org.springframework.beans.factory.annotation.Autowired
    public TaskDispatcher(HubTaskMapper taskMapper, TaskStepMapper stepMapper,
                          TaskAgentMapper taskAgentMapper, AgentRegistryMapper agentMapper,
                          AgentRunMapper runMapper, AgentExecutionService executionService,
                          TaskService taskService, HubProjectMapper projectMapper,
                          ApplicationEventPublisher events,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                                  settingReaderProvider,
                          org.springframework.beans.factory.ObjectProvider<WorkflowRegistry>
                                  workflowRegistryProvider,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.ApprovalDesk>
                                  approvalDeskProvider,
                          org.springframework.beans.factory.ObjectProvider<TaskDeliveryService>
                                  deliveryServiceProvider,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.MemoryWriter>
                                  memoryWriterProvider,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.WorktreeRemover>
                                  worktreeRemoverProvider) {
        this.taskMapper = taskMapper;
        this.stepMapper = stepMapper;
        this.taskAgentMapper = taskAgentMapper;
        this.agentMapper = agentMapper;
        this.runMapper = runMapper;
        this.executionService = executionService;
        this.taskService = taskService;
        this.projectMapper = projectMapper;
        this.events = events;
        this.settingReaderProvider = settingReaderProvider;
        this.workflowRegistryProvider = workflowRegistryProvider;
        this.approvalDeskProvider = approvalDeskProvider;
        this.deliveryServiceProvider = deliveryServiceProvider;
        this.memoryWriterProvider = memoryWriterProvider;
        this.worktreeRemoverProvider = worktreeRemoverProvider;
    }

    /**
     * 兼容构造器：不带记忆写入（老单测用）。
     */
    public TaskDispatcher(HubTaskMapper taskMapper, TaskStepMapper stepMapper,
                          TaskAgentMapper taskAgentMapper, AgentRegistryMapper agentMapper,
                          AgentRunMapper runMapper, AgentExecutionService executionService,
                          TaskService taskService, HubProjectMapper projectMapper,
                          ApplicationEventPublisher events,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                                  settingReaderProvider,
                          org.springframework.beans.factory.ObjectProvider<WorkflowRegistry>
                                  workflowRegistryProvider,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.ApprovalDesk>
                                  approvalDeskProvider,
                          org.springframework.beans.factory.ObjectProvider<TaskDeliveryService>
                                  deliveryServiceProvider) {
        this(taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper, executionService,
                taskService, projectMapper, events, settingReaderProvider, workflowRegistryProvider,
                approvalDeskProvider, deliveryServiceProvider, null, null);
    }

    /**
     * 兼容构造器：不带交付物服务（老单测用）。
     */
    public TaskDispatcher(HubTaskMapper taskMapper, TaskStepMapper stepMapper,
                          TaskAgentMapper taskAgentMapper, AgentRegistryMapper agentMapper,
                          AgentRunMapper runMapper, AgentExecutionService executionService,
                          TaskService taskService, HubProjectMapper projectMapper,
                          ApplicationEventPublisher events,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                                  settingReaderProvider,
                          org.springframework.beans.factory.ObjectProvider<WorkflowRegistry>
                                  workflowRegistryProvider,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.ApprovalDesk>
                                  approvalDeskProvider) {
        this(taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper, executionService,
                taskService, projectMapper, events, settingReaderProvider, workflowRegistryProvider,
                approvalDeskProvider, null);
    }

    /**
     * 兼容构造器：不带审批桌。
     *
     * <p>保留它是为了让既有单测（{@code TaskDispatcherSwitchTest} 等）不用改；
     * 缺审批桌时的行为必须仍然正确 —— 只是没有任务会因为审批而被唤回。
     */
    public TaskDispatcher(HubTaskMapper taskMapper, TaskStepMapper stepMapper,
                          TaskAgentMapper taskAgentMapper, AgentRegistryMapper agentMapper,
                          AgentRunMapper runMapper, AgentExecutionService executionService,
                          TaskService taskService, HubProjectMapper projectMapper,
                          ApplicationEventPublisher events,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                                  settingReaderProvider,
                          org.springframework.beans.factory.ObjectProvider<WorkflowRegistry>
                                  workflowRegistryProvider) {
        this(taskMapper, stepMapper, taskAgentMapper, agentMapper, runMapper, executionService,
                taskService, projectMapper, events, settingReaderProvider, workflowRegistryProvider,
                null);
    }

    /**
     * 取验收引擎注册表；拿不到时返回一个空注册表。
     *
     * <p>空注册表而不是 null：{@link #verify} 里就不用每处都判空，
     * 且空注册表的 {@code select} 返回 {@code Optional.empty()}，
     * 落进"没有引擎 → SKIPPED"的分支，语义已经是对的。
     */
    private WorkflowRegistry workflowRegistry() {
        WorkflowRegistry r = workflowRegistryProvider == null
                ? null : workflowRegistryProvider.getIfAvailable();
        return r == null ? new WorkflowRegistry(List.of()) : r;
    }

    /**
     * 本次执行允许的最长时间。
     *
     * <p>优先读「调度规则」页的配置（分钟），读不到退回 {@code hub.task.step-timeout-ms}。
     * 每次执行都重新读，不缓存到字段：改了配置要立刻对下一个任务生效，
     * 否则用户改完还得等重启才敢相信它生效了。
     */
    private long stepTimeoutMs() {
        com.aihub.common.SettingReader r = settingReaderProvider == null
                ? null : settingReaderProvider.getIfAvailable();
        if (r == null) {
            return stepTimeoutMs;
        }
        int minutes = r.intValue(com.aihub.common.SettingKeys.TIMEOUT_MINUTES, 0);
        return minutes > 0 ? minutes * 60_000L : stepTimeoutMs;
    }

    /**
     * 失败后自动重试的上限。{@code 0} 表示不自动重试。
     *
     * <p>每次都重新读配置而不是缓存进字段：运维把次数从 2 调到 0 之后，
     * 下一个失败的任务就该立刻不再重试，而不是等重启。
     */
    private int maxAutoRetry() {
        com.aihub.common.SettingReader r = settingReaderProvider == null
                ? null : settingReaderProvider.getIfAvailable();
        if (r == null) {
            return 0;
        }
        return Math.max(0, r.intValue(com.aihub.common.SettingKeys.RETRY_MAX, 0));
    }

    /**
     * 启动时收尾上次残留的"推进中"任务。
     *
     * <p><b>为什么必须有这一步</b>（实测踩到）：Hub 重启会杀掉正在执行 run 的线程，
     * 但 {@code hub_task.status} 还留在 RUNNING。于是这个任务永远卡在"执行中"，
     * 既不会被执行（队列里没有它）、也不会进入终态（没人推进它），
     * 队列统计里"执行中 1"永远不会归零。这类静默卡死比报错更难发现。
     *
     * <p>标 FAILED 而不是自动重排队：被打断的执行可能已经改了半个文件，
     * 直接重跑会在脏工作区上继续。留给用户看过报告后点"重试"更安全。
     */
    @jakarta.annotation.PostConstruct
    public void recoverInterrupted() {
        try {
            List<HubTask> stuck = taskMapper.selectInFlight();
            for (HubTask t : stuck) {
                int n = taskMapper.markInterrupted(t.getId(),
                        "Hub 重启导致执行中断，本次未完成。请确认工作区改动后点「重试」。");
                if (n > 0) {
                    stepMapper.selectByTask(t.getId()).stream()
                            .filter(s -> TaskStep.RUNNING.equals(s.getStatus()))
                            .forEach(s -> stepMapper.updateStatus(s.getId(), TaskStep.FAILED));
                    taskService.log(t.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_ERROR,
                            "检测到上次中断的任务，已标记失败（未自动重跑，避免在脏工作区上继续）");
                    log.warn("启动时收尾了 1 个中断的任务：{}", t.getTaskNo());
                }
            }
        } catch (RuntimeException e) {
            log.warn("收尾中断任务失败：{}", e.getMessage());
        }
    }

    /**
     * 定时取任务。
     *
     * <p>用 @Scheduled + 内存锁而不是消息队列：第一阶段单实例部署，
     * 引入 MQ 只会多一个要维护、会丢消息的组件。等真要多实例时再换。
     *
     * <p><b>为什么一次要看一批，而不是只看队头那一条</b>（实测踩到）：原来是
     * {@code selectNextQueued()} 取一条、跑不了就退回队列，下一轮再取 —— 又是它。
     * 于是只要队头那条的主 Agent 正忙（或被停用、被删），后面所有任务就一起饿死，
     * 而且症状极像"系统卡了"：队列里明明有活，谁都不动，日志里只有一行
     * "退回队列等待" 反复刷。
     *
     * <p>现在一次取 {@link #SCAN_BATCH} 条，逐条看主 Agent 能不能接：
     * 能接就派，不能接就**跳过它看下一条**，队头那条下一轮自然还会被取到。
     * 真正的并发上限由 {@link #workers()} 的池容量守着，池满就停手，剩下的留到下一轮。
     */
    @Scheduled(fixedDelayString = "${hub.task.poll-interval-ms:5000}")
    public void poll() {
        if (!enabled) {
            return;
        }
        if (!polling.compareAndSet(false, true)) {
            return; // 上一轮还没取完
        }
        try {
            List<HubTask> batch = taskMapper.selectQueuedBatch(SCAN_BATCH);
            if (batch == null || batch.isEmpty()) {
                return;
            }
            for (HubTask next : batch) {
                if (next == null || TaskStatus.terminal(TaskStatus.normalize(next.getStatus()))) {
                    continue;
                }
                if (inFlight.contains(next.getId())) {
                    continue;
                }
                if (!agentFits(next)) {
                    // 这条现在跑不了，但别挡住后面的：下一轮会再看到它
                    continue;
                }
                if (!submitTask(next, false)) {
                    // 线程池满了：剩下的留给下一轮，不丢
                    return;
                }
            }
        } finally {
            polling.set(false);
        }
    }

    /**
     * 这条任务的主 Agent 现在接得了活吗。
     *
     * <p>三道：状态可调度、没满、本调度器没把它的格子先占光。
     *
     * <p>纯读，不改任何状态 —— 真正的判定和执行都在 {@link #runTask} 里重做一遍，
     * 这里只是"别把注定要退回去的任务塞进线程池"。所以这里宁可宽松：
     * 查不到 Agent 就返回 true，让 runTask 去报那个更有用的错
     * （"主执行 Agent 不存在或已被删除"）。
     */
    private boolean agentFits(HubTask task) {
        Long agentId = task.getPrimaryAgentId();
        if (agentId == null) {
            return true;
        }
        try {
            AgentRegistry a = agentMapper.selectById(agentId);
            if (a == null) {
                return true; // 让 runTask 去报"Agent 不存在"，那句话对用户更有用
            }
            if (!AgentStatus.dispatchable(a.getStatus())) {
                return false;
            }
            // 并发上限：数据库里的忙碌数与本地预占取最大，别相加（见 agentLoad 的说明）
            int max = com.aihub.agent.service.AgentOccupancy.safeMax(a.getMaxConcurrency());
            int known = a.getCurrentSessions() == null ? 0 : a.getCurrentSessions();
            int mine = agentLoad.getOrDefault(agentId, 0);
            return Math.max(known, mine) < max;
        } catch (RuntimeException e) {
            // 查不动就交给 runTask 判断，别因为一次查询失败把整条队列憋住
            log.debug("预检任务 {} 的主 Agent 失败：{}", task.getTaskNo(), e.getMessage());
            return true;
        }
    }

    /**
     * 把任务交给工作线程。
     *
     * @return true 已提交；false 线程池已满，调用方应当停止本轮派发
     */
    private boolean submitTask(HubTask task, boolean manual) {
        if (!inFlight.add(task.getId())) {
            return true; // 已经有人在跑它，不算"池满"
        }
        Long agentId = task.getPrimaryAgentId();
        if (agentId != null) {
            agentLoad.merge(agentId, 1, Integer::sum);
        }
        try {
            workers().submit(() -> {
                try {
                    if (manual) {
                        runTask(taskMapper.selectById(task.getId()));
                    } else {
                        runTask(task);
                    }
                } catch (RuntimeException e) {
                    log.error("任务 {} {}调度异常", task.getTaskNo(), manual ? "手动" : "", e);
                    failTask(task, "调度异常：" + e.getMessage());
                } finally {
                    inFlight.remove(task.getId());
                    if (agentId != null) {
                        agentLoad.computeIfPresent(agentId, (k, v) -> v <= 1 ? null : v - 1);
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            // 池满了。任务保持在 QUEUED，把名额还回去，下一轮再取。
            // 这里绝不能凭空标失败：系统没坏，只是当前这一段满了。
            inFlight.remove(task.getId());
            if (agentId != null) {
                agentLoad.computeIfPresent(agentId, (k, v) -> v <= 1 ? null : v - 1);
            }
            log.debug("工作线程已满，任务 {} 留到下一轮", task.getTaskNo());
            return false;
        }
    }

    /**
     * 手动推进一个任务（不改队列，供接口/测试直接驱动）。
     * 已成功的任务不会被再次执行。
     */
    public void dispatchNow(HubTask task) {
        if (!enabled) {
            // 手动建任务时 dispatchNow 会绕过 poll()，所以这里也要看开关。
            // 否则维护期间关掉调度器，用户从页面建一个任务照样立刻拉起 Agent，
            // 关开关这件事就形同虚设。任务留在 QUEUED，等开回来自然会被轮询取走。
            log.info("调度器已停用，任务 {} 留在排队中", task.getTaskNo());
            return;
        }
        if (TaskStatus.terminal(task.getStatus())) {
            return;
        }
        submitTask(task, true);
    }

    /**
     * 这个任务的工作区是不是正被别的任务占着。返回 null 表示没冲突，否则是给人看的原因。
     *
     * <p>抽成单独一个方法而不是写进 {@code runTask}，是因为它要能被单测直接钉住：
     * 「三个任务共用目录」这件事在库里是既成事实，只能在执行期兜住。
     */
    private String worktreeConflict(HubTask task) {
        String cwd = task.getWorktreePath();
        if (cwd == null || cwd.isBlank()) {
            return null;
        }
        List<HubTask> holders;
        try {
            holders = taskMapper.selectHoldingWorktree(cwd, task.getId(), true);
        } catch (RuntimeException e) {
            log.warn("检查任务 {} 的工作区占用失败，放行：{}", task.getTaskNo(), e.getMessage());
            return null;
        }
        if (holders == null || holders.isEmpty()) {
            return null;
        }
        HubTask h = holders.get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("工作目录 ").append(cwd).append(" 还归 ").append(h.getTaskNo())
                .append("（").append(TaskStatus.label(h.getStatus())).append("）用着");
        if (holders.size() > 1) {
            sb.append("，另外还有 ").append(holders.size() - 1).append(" 个任务也在这个目录里");
        }
        sb.append("。两个任务共用一个目录会互相踩：它的改动会被算进本次，"
                + "它的坏文件也会让本次一出门就编译失败。本次没有动任何文件。"
                + "请先处理掉 " + h.getTaskNo() + "，或者把这个任务换成独立工作区");
        return sb.toString();
    }

    private void runTask(HubTask task) {
        // 重新读一遍：入队到真正执行之间可能已被取消
        task = taskMapper.selectById(task.getId());
        if (task == null || !TaskStatus.runnable(TaskStatus.normalize(task.getStatus()))) {
            return;
        }

        Long agentId = task.getPrimaryAgentId();
        AgentRegistry agent = agentId == null ? null : agentMapper.selectById(agentId);
        if (agent == null) {
            failTask(task, "主执行 Agent 不存在或已被删除");
            return;
        }
        // 工作区里住着别人的半成品就别开工。建任务时已经拦过一次，这里是第二道：
        // 老数据里存在三个任务共用一个目录的情况（TASK-10015/10016/10017 实测），
        // 它们当初是绕过了第一道拦进来的，现在还躺在库里。真让它们跑起来，
        // 别人的坏文件会被算进本次 diff、也会让本次一出门就编译失败，
        // 而失败原因会记在它自己头上，看起来像是它自己搞坏的。
        String conflict = worktreeConflict(task);
        if (conflict != null) {
            // 文案里带"工作目录"，是刻意让 AutoRetryPolicy 认成不可重试 —— 占了就是占了，
            // 再跑一遍还是同一个目录、同一个人占着，只会白烧一轮。
            failTask(task, conflict);
            return;
        }
        if (!AgentStatus.dispatchable(agent.getStatus())) {
            // Agent 恰好被别人占了：回到队列，不消耗重试次数
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "Agent " + agent.getDisplayName() + " 当前为"
                            + AgentStatus.label(agent.getStatus()) + "，任务退回队列等待");
            taskService.transition(task, TaskStatus.RUNNING);
            taskService.transition(task, TaskStatus.QUEUED);
            return;
        }

        taskService.transition(task, TaskStatus.RUNNING);
        task.setStartedAt(java.time.LocalDateTime.now());
        taskMapper.updateById(task);
        taskService.log(task.getId(), TaskLog.TYPE_STATE, "开始执行，主 Agent=" + agent.getDisplayName()
                + "（" + agent.getAgentKey() + "）");

        String cwd = task.getWorktreePath();
        AgentRun lastRun = null;
        try {
            // 逐步执行
            while (true) {
                Long taskId = task.getId();
                HubTask current = taskMapper.selectById(taskId);
                if (current == null) {
                    // 任务行被人删了。老代码这里会把 null 传进 log() 再吃一个 NPE，
                    // 最后在 catch 里对着一具空壳 failTask —— 报出来的话完全对不上。
                    log.warn("任务 id={} 已被删除，停止推进", taskId);
                    return;
                }
                task = current;
                if (TaskStatus.CANCELLED.equals(task.getStatus())
                        || TaskStatus.PAUSED.equals(task.getStatus())) {
                    taskService.log(task.getId(), TaskLog.TYPE_STATE,
                            "任务在" + TaskStatus.label(task.getStatus()) + "状态下停止推进");
                    return;
                }
                TaskStep step = stepMapper.selectNextReady(task.getId());
                if (step == null) {
                    break; // 没有可执行的步骤了
                }
                StepOutcome outcome = executeStep(task, step, agent, cwd);
                lastRun = outcome.run();

                // 「是不是我们叫它停的」必须排在最前面，排在挂起/排队/失败三个分支之前。
                //
                // 顺序放反的后果实测过（TASK-10137）：用户在 run 跑到一半时点取消，
                // 而这一轮恰好还留着一张待审批单，于是先撞上 isSuspended 分支 ——
                // suspendForApproval 想把任务改成 WAITING_APPROVAL，可它已经是 CANCELLED，
                // transition 抛异常，最后落成一句「无法写入挂起状态」的 WARN。
                // 任务本身没错（终态保护挡住了），但那句 WARN 把一次正常的取消报成了故障，
                // 排查的人会被引到审批模块去；同时步骤还被退回 PENDING，
                // 页面上看着"还能继续跑"。
                HubTask now = taskMapper.selectById(task.getId());
                if (now != null && (TaskStatus.CANCELLED.equals(now.getStatus())
                        || TaskStatus.PAUSED.equals(now.getStatus()))) {
                    task = now;
                    taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                            "步骤 " + step.getSeq() + " 被中止（任务已"
                                    + TaskStatus.label(task.getStatus()) + "），不计为执行失败");
                    if (TaskStatus.PAUSED.equals(task.getStatus())) {
                        // 暂停是会恢复的，步骤退回 PENDING 才能被重新领走。
                        // 取消不会恢复，步骤就停在原处，别再制造"看着还能跑"的假象。
                        stepMapper.updateStatus(step.getId(), TaskStep.PENDING);
                    }
                    return;
                }

                if (outcome.isSuspended()) {
                    // 单号从 outcome 带过来，不再回头查库：这中间 run 可能已被清理，
                    // 查不到就会把"在等审批"误判成"没跑成"。
                    suspendForApproval(task, step, outcome.approvalNo());
                    return;
                }
                if (outcome.queueBack()) {
                    // Agent 忙不是失败，是排队。步骤退回 PENDING 让下一次重新领，
                    // 任务回 QUEUED —— 不消耗重试次数，也不算进失败统计。
                    stepMapper.updateStatus(step.getId(), TaskStep.PENDING);
                    taskService.transition(task, TaskStatus.QUEUED);
                    taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                            "步骤 " + step.getSeq() + " 要用的 Agent 正忙，任务退回队列等待：" + outcome.reason());
                    return;
                }
                if (lastRun == null || !AgentRun.STATUS_SUCCESS.equals(lastRun.getStatus())) {
                    // 走到这里，"是不是我们叫它停的"上面已经排除了，就是它自己没跑成。
                    // 单步失败：不再继续后续步骤
                    markStepFailed(step, outcome.reason());
                    failTask(task, "步骤 " + step.getSeq() + " 执行失败：" + outcome.reason());
                    return;
                }
            }

            // 所有步骤完成 → 验收
            //
            // 但这中间有个窗口：最后一步刚跑完、验收还没开始，用户正好点了取消。
            // 光靠循环顶部那道判断挡不住 —— 那时候循环已经不转了，接下来就是
            // 编译、测试、合并、判成功，一条龙跑完再把一个已取消的任务改成成功
            // （transition 会因为当前状态不是 VERIFYING 之外而抛错，整个 runTask
            // 掉进 catch，最后报一句莫名其妙的"执行异常"）。
            // 所以出门前再确认一次：它还是不是我们要收尾的那个任务。
            HubTask beforeVerify = taskMapper.selectById(task.getId());
            if (beforeVerify == null) {
                return;
            }
            if (TaskStatus.CANCELLED.equals(beforeVerify.getStatus())
                    || TaskStatus.PAUSED.equals(beforeVerify.getStatus())) {
                taskService.log(beforeVerify.getId(), TaskLog.TYPE_STATE,
                        "任务在" + TaskStatus.label(beforeVerify.getStatus())
                                + "状态下停止推进（步骤都已完成，但没有进入验收，改动留在工作区）");
                return;
            }
            task = beforeVerify;

            taskService.transition(task, TaskStatus.VERIFYING);
            taskService.log(task.getId(), TaskLog.TYPE_STATE, "全部步骤完成，进入验收");
            BuildOutcome bo = verify(task, cwd);
            task.setBuildResult(bo.result());
            task.setTestResult(bo.testResult());
            task.setDiffStat(bo.diffStat());
            taskMapper.updateById(task);

            // 验收结论一起判：编译失败和测试失败都算没通过。
            //
            // 这里原来只判编译（"FAILED".equals(bo.result())），测试红了照样进
            // SUCCESS —— 实测 TASK-10122 的日志写着"任务成功：编译通过，测试失败"，
            // 微信那头收到的是"任务成功"。一个带着红测试的任务被记成成功，
            // 后面所有"成功率""Agent 战绩"的统计就都是假的。
            String reject = verificationFailure(bo.result(), bo.testResult(), bo.detail());
            if (reject != null) {
                failTask(task, reject);
                return;
            }

            // 复核：中等以上任务在派发时挑了一个复核者，但此前全仓只有
            // "写 hub_task_agent 记录"这一半，执行路径从没派过它 ——
            // 库里三条复核记录停在 ASSIGNED，界面写着"复核者：X"实际没跑。
            // 复核在编译测试通过之后、判 SUCCESS 之前做，结论并入执行报告。
            ReviewPlanner.Outcome review = runReview(task, cwd, bo);

            // 复核结论参与判定，但只有一种情况会改变终态：复核者在最后一行
            // 明确写了「结论：有问题」。
            //
            // 为什么只认这一种：正文里几乎必然出现"这段有问题的地方在于"这类词，
            // 全文匹配会把一篇"整体可以接受，只一处变量名有问题"的复核判成否决，
            // 复核就变成了随机否决器。只看结论行，含义是明确的。
            //
            // 为什么敢让模型否掉一个编译测试都通过的任务：这里判的是"改动有没有
            // 真的实现需求"，编译通过回答不了这个问题（改错文件也能编译通过）。
            // 而且理由里带「复核未通过」四个字，AutoRetryPolicy 认得出它是可重试的 ——
            // 换一个 Agent 再做一遍，比把一次跑偏的改动记成成功更划算。
            if (review.verdict().blocking()) {
                // 把复核者的原话留下来，下一轮执行前回灌进去。
                //
                // 没有这一步时，"复核不通过 → 换将 → 重跑"只是换了个 Agent 重做同一件事：
                // 新 Agent 拿到的 prompt 与上一轮一字不差，它没有任何理由做出不同的改动，
                // 复核者看到同样的代码自然给出同样的结论。三轮下来任务 FAILED，
                // 而真正被指出的那个缺陷一次都没被改过。
                //
                // 实测 TASK-10135：三次复核都指向同一个真 bug
                // （判「合格」时 recordNote 置 null，MyBatis-Plus 默认 NOT_NULL 策略
                // 让 updateById 跳过该字段，上一轮写的记录事项清不掉），
                // 而三次执行者都没动那一处 —— 不是它不肯改，是它从没被告知过。
                task.setReviewFeedback(truncate(review.text(), 4000));
                taskMapper.setReviewFeedback(task.getId(), task.getReviewFeedback());
                failTask(task, "复核未通过（" + review.verdict().label() + "）："
                        + truncate(review.text(), 1500));
                return;
            }

            // 抓交付物：改动清单 + diff 全文 + （按项目配置）本地提交。
            //
            // 必须在判 SUCCESS 之前、在 finalize 回写之前做：
            //   - commit 会改变工作区状态，晚于 diff 抓取就抓不到"未提交时的样子"；
            //   - diffStat 要用真实抓取结果覆盖，而不是原来那句"改动文件 N 个"。
            // 这一步整体吞异常：抓不到成果不该让一个真干成了活的任务变成失败，
            // 但那句"抓不到"会如实写进日志与 diffStat，不假装成功。
            Capture capt = captureDelivery(task, cwd, agent, lastRun);

            // 用真实抓取到的统计覆盖验收阶段那句粗略的「改动文件 N 个」。
            // 两个数打架（验收说 0 个、实际改了 3 个）是修复前最刺眼的症状之一，
            // 而根因就是验收那边只数行数、没有把改动真的存下来。
            if (capt != null && capt.diffStat() != null) {
                task.setDiffStat(capt.diffStat());
            }

            // 改代码的任务交了白卷，必须当场留痕：只写进报告的话，用户得读完全文
            // 才能注意到；日志里这条 WARN 让「任务成功但可疑」在任务日志里就能搜到。
            String zero = zeroChangeWarning(task.getTaskType(),
                    capt == null ? null : capt.files(), capt == null ? null : capt.commitSha());
            if (zero != null) {
                taskService.log(task.getId(), TaskLog.TYPE_SYSTEM, TaskLog.LEVEL_WARN, zero);
            }

            // 合并回默认分支。放在这里而不是"回收工作区的时候"：
            // 回收是几小时后另一个定时器干的事，那时任务分支可能已经被删、
            // 项目配置也可能已经改了 —— 合并该紧跟着产出它的那一刻做。
            //
            // 注意它必须在 captureDelivery 之后：那一步才在任务分支上留下提交，
            // 没有提交就没有东西可合。
            MergeOutcome merged = mergeBackToDefault(task, cwd, capt);

            taskService.transition(task, TaskStatus.SUCCESS);
            task.setFinishedAt(java.time.LocalDateTime.now());
            task.setResultSummary(buildResultSummary(task, agent, lastRun, bo, review, capt, merged));
            taskMapper.updateById(task);
            // 重试成功的任务，库里那条上一轮的错误信息必须抹掉。
            // updateById 对 null 字段是忽略的（FieldStrategy.NOT_NULL），
            // 所以要在 updateById 之后再显式清一次，否则页面会出现
            // "成功"和"Hub 重启导致执行中断"同时显示的荒谬组合。
            taskMapper.clearError(task.getId());
            task.setErrorMessage(null);
            // 任务成了，上一轮的复核批语也就失效了 —— 不清掉的话，
            // 一个 SUCCESS 的任务行上还挂着"判合格时旧记录事项不会被清空"，
            // 下次打开详情的人会以为它没改。见 HubTaskMapper#setReviewFeedback。
            if (task.getReviewFeedback() != null) {
                taskMapper.setReviewFeedback(task.getId(), null);
                task.setReviewFeedback(null);
            }
            // 任务收尾了，参战记录也必须收尾。
            // 之前这里只更新了 hub_task，task_agent 里那条 PRIMARY 永远停在 RUNNING——
            // 页面上"执行 Agent"那一栏显示"执行中"，但任务已经成功了，自相矛盾。
            TaskAgent prim = primaryRecord(task, agent);
            if (prim != null) {
                taskAgentMapper.updateStatus(prim.getId(), TaskAgent.STATUS_DONE);
            }
            // 剩下的（比如简单任务派不出复核、或复核被跳过）也收尾成 SKIPPED。
            // 不收尾的话它们会永远停在"已分配"，页面看着像还有人没干完。
            // 记 SKIPPED 而不是 DONE：它确实没干活，写成 DONE 会让"参战 Agent"
            // 的数量虚高，复盘时以为一个任务真有好几个模型在跑。
            taskService.closeParticipants(task.getId(), TaskAgent.STATUS_SKIPPED);
            taskService.log(task.getId(), TaskLog.TYPE_STATE, "任务成功：" + bo.summary());
            updateAgentStats(agent, true);
            publishOutcome(task, TaskStatus.SUCCESS, task.getResultSummary(), null, agent);
            rememberOutcome(task, agent, TaskStatus.SUCCESS, bo.summary(), review,
                    capt == null ? null : capt.diffStat());

        } catch (RuntimeException e) {
            log.error("任务 {} 执行异常", task.getTaskNo(), e);
            failTask(task, "执行异常：" + e.getMessage());
        }
    }

    /**
     * 找出"本轮真正在干活的那个 Agent"对应的参战记录：必须是 PRIMARY 角色。
     *
     * <p>这里原来只按 agent_id 匹配，不看 role。实测 TASK-10123 的代价：
     * 换将重试后主执行者从 claude 变成 codex，而 codex 在这条任务上同时有一条
     * REVIEWER 记录（id 更小，排在 selectByTask 结果的前面）。于是建会话时命中的是
     * 那条复核记录 —— 复核记录被标成"执行中"并挂上了会话，真正的新 PRIMARY
     * 记录 session_id 永远是 NULL；收尾时同样把它标成 DONE，而新主记录停在
     * "已分配"。连带后果是 {@code TaskService.retry} 里重置复核者的动作
     * （把 REVIEWER 改回 ASSIGNED）被这里又改回 RUNNING，下一轮复核被
     * {@code ReviewPlanner} 判成"上一次已经执行过"而跳过 —— 上一轮复核
     * 说的"有问题"就这么被无声吞掉，任务照样 SUCCESS。
     *
     * <p>找不到本 Agent 的 PRIMARY 记录时退回任意一条 PRIMARY，再找不到才返回
     * null：宁可把记录挂到"这条任务的主执行者"身上，也不要错挂到复核者身上。
     *
     * <p>包内可见（不是 private）是为了让单测能直接钉住"绝不返回 REVIEWER"这条性质 ——
     * 这个缺陷就是靠"看起来在按 Agent 找人"混过去的。
     */
    TaskAgent primaryRecord(HubTask task, AgentRegistry agent) {
        if (task == null || task.getId() == null) {
            return null;
        }
        List<TaskAgent> all = taskAgentMapper.selectByTask(task.getId());
        if (all == null || all.isEmpty()) {
            return null;
        }
        Long agentId = agent == null ? null : agent.getId();
        for (TaskAgent ta : all) {
            if (ta != null && TaskAgent.ROLE_PRIMARY.equals(ta.getRole())
                    && agentId != null && agentId.equals(ta.getAgentId())) {
                return ta;
            }
        }
        for (TaskAgent ta : all) {
            if (ta != null && TaskAgent.ROLE_PRIMARY.equals(ta.getRole())) {
                return ta;
            }
        }
        return null;
    }

    /**
     * 这一步真正发给 Agent 的话：拆解出来的原描述 + 上一轮复核的否决意见。
     *
     * <p><b>为什么不能只发原描述</b>：复核否决之后走的是"换将 + 重跑"，
     * 而重跑把步骤重置成 PENDING 时用的是同一句 {@code description}。
     * 新 Agent 看到的任务和上一轮一模一样，它没有任何理由做出不同的改动，
     * 复核者看到同样的代码自然给出同样的结论 —— 这是 TASK-10135 连跑三轮
     * 三轮都被否、最后 FAILED 的完整机制。
     *
     * <p><b>为什么放在这里而不是改写 {@code hub_task_step.description}</b>：
     * 原描述是用户需求的产物，属于"这次要做什么"；复核意见是"上一次哪里没做到"，
     * 只对下一轮有效。写进步骤行会污染历史记录，而且重试次数一多就分不清
     * 哪些话是需求、哪些话是复盘。
     *
     * <p><b>为什么必须写清"不要从头再来一遍"</b>：不加这一句，Agent 的默认反应是
     * 把整个任务重做一遍（它不知道上一轮的改动还在工作区里），于是上一轮做对的部分
     * 被推翻、做错的部分也没被针对。实测中换将后的执行者经常从零开始重写文件。
     */
    static String stepPrompt(HubTask task, TaskStep step) {
        String base = step == null ? "" : safe(step.getDescription(), "");
        String feedback = task == null ? null : task.getReviewFeedback();
        if (feedback == null || feedback.isBlank()) {
            return base;
        }
        return base + "\n\n"
                + "【上一轮复核没有通过，这是它指出的问题 —— 请在**现有改动**上针对性修掉，不要从头重做】\n"
                + feedback.trim() + "\n"
                + "【说明】上一轮的改动还在这个工作区里（可能已提交到当前任务分支）。"
                + "先用 git log / git diff 看清楚已经改了什么，再把上面这些具体问题逐条改掉；"
                + "复核者会按它自己写的这几点重新检查。";
    }

    /**
     * 跑一个步骤：建会话（复用或新建）→ 发起 run → 等它到终态。
     *
     * <p>会话建不起来时不留"未取得执行结果"这种无信息量的错误——实测踩到过：
     * 目录非法时最终只显示"步骤 1 执行失败：未取得执行结果"，用户完全看不出
     * 是自己传错了路径。所以这里把异常原文带出去，由调用方写进 errorMessage。
     */
    private StepOutcome executeStep(HubTask task, TaskStep step, AgentRegistry agent, String cwd) {
        stepMapper.updateStatus(step.getId(), TaskStep.RUNNING);
        step.setStatus(TaskStep.RUNNING);
        taskService.log(task.getId(), TaskLog.TYPE_STATE, "步骤 " + step.getSeq() + "/"
                + stepMapper.countByTask(task.getId()) + " 开始：" + step.getTitle());
        try {
            String sessionKey = "task-" + task.getId() + "-" + agent.getAgentKey();
            var session = executionService.createSession(agent.getAgentKey(), cwd,
                    "任务 " + task.getTaskNo() + " 步骤 " + step.getSeq());
            sessionKey = session.getSessionKey();
            TaskAgent prim = primaryRecord(task, agent);
            if (prim != null) {
                taskAgentMapper.updateSession(prim.getId(), session.getId());
                taskAgentMapper.updateStatus(prim.getId(), TaskAgent.STATUS_RUNNING);
            }
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, "已建立 ACP 会话 " + session.getAcpSessionId()
                    + "，模型 " + safe(session.getModel(), "默认"));

            AgentRun run = executionService.startRun(sessionKey, stepPrompt(task, step),
                    task.getId(), task.getTaskNo());
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, "已下发执行：" + run.getRunNo());
            RunWait wait = awaitRun(run.getId(), stepTimeoutMs());
            AgentRun finished = wait.run();
            step.setRunId(run.getId());

            // 先问"这轮是不是在等审批"，而且**必须在判成功之前问**。
            //
            // 原先这一问写在下面的 else if 里，只有 run 非成功才走得到。实测 TASK-10131：
            // Agent 要执行 git push，审批门回了 cancelled，但它没停 —— 绕开这条命令把
            // 其余活干完、正常收尾，run 记成 SUCCESS。于是：
            //   · 挂起检查被跳过，任务一路走到 SUCCESS；
            //   · 那张 CRITICAL 级的 push 审批单在任务收尾时被作废（"任务成功，不用再批了"）；
            //   · 结果是"批准了也执行不了、不批准也没发生"—— 门看着在，其实谁都没拦。
            // Agent 收到 cancelled 之后继续干活是它的自由，我们只能以"有没有产生挂起单"
            // 为准：只要有单，这一步就没做完，必须停下来等人。
            // （它也必须排在超时分支之前：Agent 是在等审批才挂住的，判超时会把
            //   "等人点头"误报成"卡死了"，还顺手把那张审批单作废掉。）
            if (finished != null) {
                String pendingNo = executionService.pendingApprovalOf(run.getId());
                if (pendingNo != null) {
                    return StepOutcome.suspended(finished, pendingNo);
                }
            }

            // 到点没等到终态：说清楚超时了，并把还在跑的 Agent 叫停。
            // 不叫停的代价是真实的 —— 步骤已经判负，Agent 继续跑完只剩白烧
            // 模型调用，还可能在我们判定失败之后又往工作区里写东西。
            // cancel 对"刚结束的 run"会抛错（它确实结束了，是好事），吞掉即可。
            if (wait.timedOut()) {
                try {
                    executionService.cancel(run.getId());
                } catch (RuntimeException ce) {
                    taskService.log(task.getId(), TaskLog.TYPE_AGENT, TaskLog.LEVEL_WARN,
                            "步骤超时后尝试叫停 Agent 没有成功（它可能刚好自己跑完了）：" + ce.getMessage());
                }
                String why = stepTimeoutReason(stepTimeoutMs(),
                        finished == null ? null : finished.getStatus(), run.getId());
                taskService.log(task.getId(), TaskLog.TYPE_AGENT, TaskLog.LEVEL_ERROR,
                        "步骤 " + step.getSeq() + " 超时：" + why);
                return StepOutcome.failed(finished, why);
            }

            if (finished != null && AgentRun.STATUS_SUCCESS.equals(finished.getStatus())) {
                step.setStatus(TaskStep.SUCCESS);
                step.setOutputSummary(truncate(safe(finished.getOutput(), ""), 2000));
                step.setFinishedAt(java.time.LocalDateTime.now());
                stepMapper.updateById(step);
                taskService.log(task.getId(), TaskLog.TYPE_AGENT,
                        "步骤 " + step.getSeq() + " 成功，改动 " + nz(finished.getFilesChanged())
                                + " 个文件（+" + nz(finished.getAddedLines()) + "/-" + nz(finished.getDeletedLines()) + "）");
                if (finished.getOutOfBoundFiles() != null && !finished.getOutOfBoundFiles().isBlank()) {
                    taskService.log(task.getId(), TaskLog.TYPE_SYSTEM, TaskLog.LEVEL_ERROR,
                            "检测到工作目录之外的改动：" + finished.getOutOfBoundFiles());
                }
                return StepOutcome.done(finished);
            } else if (finished != null) {
                // 挂起的情况已经在上面统一问过了，走到这里就是真的没成。
                return StepOutcome.failed(finished, "执行未成功（" + finished.getStatus() + "）："
                        + safe(finished.getError(), safe(finished.getStopReason(), "无更多信息")));
            }
            return StepOutcome.done(finished);
        } catch (RuntimeException e) {
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (isAgentBusy(e)) {
                // 这里刻意不写 ERROR 级日志：这不是故障，是排队。
                // 打成错误会让"今天有几个错误"这种看板长期飘红，
                // 真正要看故障的人反而不看了。
                taskService.log(task.getId(), TaskLog.TYPE_AGENT, TaskLog.LEVEL_WARN,
                        "步骤 " + step.getSeq() + " 暂时无法开始：" + why);
                return StepOutcome.busy(why);
            }
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, TaskLog.LEVEL_ERROR,
                    "步骤 " + step.getSeq() + " 无法执行：" + why);
            return StepOutcome.broken(why);
        }
    }

    /**
     * 这个异常是不是"Agent 已达最大并发"。
     *
     * <p>按错误码判而不是按消息文案判：文案是给人看的，随时可能改措辞，
     * 而错误码是接口契约的一部分。{@code AGENT_BUSY} 是 30003。
     */
    static boolean isAgentBusy(RuntimeException e) {
        if (e instanceof com.aihub.common.BusinessException be) {
            return be.getCode() == com.aihub.common.ErrorCode.AGENT_BUSY.getCode();
        }
        return false;
    }

    /**
     * 一个步骤跑完之后的三件事：拿到什么 run、失败原因是什么、要不要把任务退回队列。
     *
     * <p><b>为什么要有这个 record</b>：这三样原来靠一个成员变量 {@code lastStepError} 传递。
     * 那个变量的注释写着"派发是单线程串行跑一个任务的步骤，所以不会被并发写乱"——
     * 前提早就不成立了：{@code workers} 是 {@code newCachedThreadPool()}，
     * 多个任务可以同时在跑。于是任务 A 的真实失败原因会被写进任务 B 的报告里，
     * 而读者看到的是"未取得执行结果"这种什么也没说的文案。
     * 上下文该跟着值一起流动，不该寄存在单例上。
     *
     * @param run       执行记录；步骤压根没跑起来时为 {@code null}
     * @param reason    失败原因；成功或挂起时为 {@code null}
     * @param queueBack 是否该把任务退回队列而不是判失败
     */
    record StepOutcome(AgentRun run, String reason, boolean queueBack, String approvalNo) {

        static StepOutcome done(AgentRun run) {
            return new StepOutcome(run, null, false, null);
        }

        static StepOutcome failed(AgentRun run, String reason) {
            return new StepOutcome(run, reason, false, null);
        }

        /** 步骤没跑起来（建会话就炸了）。没有 run 可依，原因只能靠这句话带出去。 */
        static StepOutcome broken(String reason) {
            return new StepOutcome(null, reason, false, null);
        }

        /**
         * 这一轮被审批门拦下了，等人点头。
         *
         * <p>与 {@code done} 的区别只在有没有单号：run 可能记的是 SUCCESS（Agent 绕开
         * 被拦的命令、把别的活干完了），也可能记的是 CANCELLED。两种都算"这步没做完"。
         * 单号放进 record 而不是让调用方再查一次库，是因为这中间的几秒里 run 可能已被
         * 清理，查不到就又会判成"没挂起"。
         */
        static StepOutcome suspended(AgentRun run, String approvalNo) {
            return new StepOutcome(run, null, false, approvalNo);
        }

        boolean isSuspended() {
            return approvalNo != null;
        }

        /**
         * Agent 被占用了 —— 这不是失败，是排队。
         *
         * <p>体检报告 P0-3：{@code createSession} 抛 {@code AGENT_BUSY} 之后，
         * 这个异常被 {@code catch (RuntimeException)} 吞成失败原因，任务直接判 FAILED。
         * 而"退回队列"的保护写在 {@code runTask} 开头，判据是
         * {@code !AgentStatus.dispatchable(status)} —— 它只在状态不是 ONLINE 时触发。
         * 并发时刻这个 Agent 的状态恰恰还是 ONLINE（忙碌从来不落库），
         * 于是最常见的"两个任务撞同一个 Agent"场景下，那条保护一次都不会生效。
         * 结果是：调度器认为自己选中了一个可用的 Agent，实际撞墙，然后把任务判死。
         */
        static StepOutcome busy(String reason) {
            return new StepOutcome(null, reason, true, null);
        }
    }

    /**
     * 轮询等 run 到终态。Agent 一次真实执行可能几分钟，所以给足超时。
     *
     * <p>返回 {@link RunWait} 而不是裸快照，是为了把「到点没等到」和「真跑完了」
     * 分开：到点没等到时，调用方要给的是一句"超时了、已叫停、东西还在"，
     * 而不是把 RUNNING 快照当成失败原因，报成一句谁也看不懂的
     * 「执行未成功（RUNNING）：无更多信息」—— 实测 TASK-10004 就是这么留下来的。
     */
    private RunWait awaitRun(Long runId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            AgentRun r = runMapper.selectById(runId);
            if (r != null && isTerminal(r.getStatus())) {
                return new RunWait(r, false);
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new RunWait(runMapper.selectById(runId), false);
            }
        }
        AgentRun last = runMapper.selectById(runId);
        return new RunWait(last, last == null || !isTerminal(last.getStatus()));
    }

    /** {@link #awaitRun} 的结果：run 快照 + 是不是等到超时仍没有终态。 */
    record RunWait(AgentRun run, boolean timedOut) {
    }

    /** run 是否到了终态。实体上只有实例方法；等待循环里拿的是快照，用得上字符串版。 */
    static boolean isTerminal(String status) {
        return AgentRun.STATUS_SUCCESS.equals(status) || AgentRun.STATUS_FAILED.equals(status)
                || AgentRun.STATUS_CANCELLED.equals(status) || AgentRun.STATUS_TIMEOUT.equals(status);
    }

    /** 验收结果。 */
    private record BuildOutcome(String result, String testResult, String diffStat, String summary, String detail) {
    }

    /**
     * 验收：编译 + 测试 + Diff 统计。
     *
     * <p>绝不因为"Agent 说它编译过了"就跳过——需求原话是"Agent 完成任务后不能直接认定成功"。
     *
     * <p><b>怎么验由 {@link WorkflowRegistry} 决定</b>（阶段八 8.9 拆出去的扩展点）。
     * 原先是写死的 Maven 流程，接第二种工程就得改这个 800 行的类。
     * 现在本方法只做三件与工程类型无关的事：
     * <ol>
     *   <li>定位构建目录（多模块仓的 pom 在 {@code pms-server/} 这类子目录）；</li>
     *   <li>把项目配置的构建/测试命令交给引擎；</li>
     *   <li>统计改动量并把引擎日志落库。</li>
     * </ol>
     *
     * <p>Diff 统计<b>不</b>放进引擎：它跟"这个工程怎么构建"没关系，
     * 无论什么类型都要统计，放引擎里每个实现都得抄一遍，抄漏一个就少一份报告。
     */
    private BuildOutcome verify(HubTask task, String cwd) {
        Path dir = Path.of(cwd == null ? "" : cwd);
        String diff = diffStat(dir);

        // 先定"在哪编译"，再定"编译什么"。
        //
        // 顺序不能反：项目配的 build_command 是 mvn -DskipTests compile，
        // 这条命令必须在有 pom.xml 的目录里跑。mgiot-pms 的 pom 在
        // pms-server/ 下，在仓库根目录跑直接报 "no POM in this directory"，
        // 于是任务会被判成"编译失败"——比原来的假成功更糟。
        Path module = findBuildModule(dir);
        Path workDir = module != null ? module : dir;

        WorkflowContext ctx = new WorkflowContext(
                task.getTaskNo(), task.getId(), task.getTaskType(),
                dir, workDir,
                configuredCommand(task, true), configuredCommand(task, false));

        VerifyResult result;
        Optional<WorkflowEngine> engine = workflowRegistry().select(ctx);
        if (engine.isEmpty()) {
            // 没有引擎可选中（理论上兜底引擎恒 supports，只可能发生在
            // 引擎全部加载失败时）。明确说"没验"，不假装成功。
            taskService.log(task.getId(), TaskLog.TYPE_BUILD, TaskLog.LEVEL_WARN,
                    "没有可用的工作流引擎，未执行验收 —— 结果记为 SKIPPED，不代表已验证");
            result = VerifyResult.skipped("没有可用的工作流引擎，未执行验收", List.of());
        } else {
            taskService.log(task.getId(), TaskLog.TYPE_BUILD,
                    "验收引擎：" + engine.get().displayName() + "（" + engine.get().name() + "）");
            try {
                result = engine.get().verify(ctx, this::runCommand);
            } catch (RuntimeException e) {
                // 引擎抛异常不该让任务变成"执行异常"：那是调度器自己的错。
                // 记下异常并判编译失败，用户能看到原因且能重试。
                log.error("验收引擎 {} 执行异常", engine.get().name(), e);
                result = VerifyResult.buildFailed("验收引擎异常：" + e.getMessage(), List.of());
            }
        }

        for (VerifyResult.LogLine line : result.logs()) {
            taskService.log(task.getId(), line.type(), line.level(), line.message());
        }
        taskService.log(task.getId(), TaskLog.TYPE_BUILD, "改动统计：" + diff);

        // 编译失败的结论固定写"编译失败"，不让引擎自定义措辞：
        // 任务详情页的红色标签和自动重试的判定都看 build === FAILED，
        // 摘要文案与判定结论必须一致，否则会出现"标签是失败、摘要是通过"。
        String summary = VerifyResult.FAILED.equals(result.build())
                ? "编译失败"
                : result.summary();
        return new BuildOutcome(result.build(), result.test(), diff, summary, result.detail());
    }

    /**
     * 验收不通过的理由；通过时返回 {@code null}。
     *
     * <p>抽成静态纯函数是为了能一行一个用例钉住：判错的代价很不对称 ——
     * 放行一个测试红了的任务，等于把"改坏了"记成"改好了"；误杀则只是让
     * 用户多点一次重试。
     *
     * <p>口径（用户 2026-12-04 明确要求「测试失败就判任务失败」）：
     * <ul>
     *   <li>compiled=FAILED → 失败，理由说编译没过；</li>
     *   <li>compiled=SUCCESS、test=FAILED → 失败，理由说测试没过。
     *       <b>不再</b>因为"可能是既有失败"就放行 —— 那种判断机器做不了，
     *       系统能负责的是"如实判失败并写清楚哪一步红」，让人去看；</li>
     *   <li>test=SKIPPED（项目没配测试命令或引擎不适用）→ <b>不算失败</b>。
     *       "没测"与"测了没过"是两件事，把没测也算失败会让 Node 这类
     *       没配 test_command 的项目永远无法成功。</li>
     * </ul>
     *
     * @param build 编译结论 SUCCESS / FAILED / SKIPPED
     * @param test  测试结论 SUCCESS / FAILED / SKIPPED
     * @param detail 引擎给的失败详情（已截断），会拼进理由
     */
    static String verificationFailure(String build, String test, String detail) {
        boolean buildBad = VerifyResult.FAILED.equals(build);
        boolean testBad = VerifyResult.FAILED.equals(test);
        if (!buildBad && !testBad) {
            return null;
        }
        String tail = detail == null || detail.isBlank() ? "" : "：" + detail;
        if (buildBad) {
            return "编译验收未通过" + tail;
        }
        return "测试未通过（编译已通过）。测试红了不判成功" + tail;
    }

    /**
     * 步骤等待超时的失败原因。包级可见纯函数，一行一个用例钉住。
     *
     * <p>为什么不能只回「执行未成功（RUNNING）：无更多信息」：那是把数据库状态码
     * 直接甩给用户，三个要素全丢了 —— 等了多久、还能不能等、东西丢没丢。
     * 实测 TASK-10004 的失败原因就是这么一句话，事后完全无法判断该重试还是该放弃。
     */
    static String stepTimeoutReason(long waitedMs, String lastStatus, Long runId) {
        long minutes = Math.max(1, waitedMs / 60_000);
        String runRef = runId == null ? "" : "（run #" + runId + "）";
        return "执行超时：等了 " + minutes + " 分钟仍没有等到执行终态（最后状态："
                + (lastStatus == null || lastStatus.isBlank() ? "未知" : lastStatus)
                + "），已叫停这次执行" + runRef
                + "。可能任务量超出时限、Agent 卡住或会话失去响应；"
                + "已产生的输出和改动都保留在工作区里，可在执行日志查看，重试会接着这份工作区继续。";
    }

    /**
     * 声称要改代码的任务，交付时却零改动 —— 返回提醒文案；正常时返回 {@code null}。
     *
     * <p>实测 TASK-10006：「给 MathUtil 增加一个 add 方法」，任务记成 SUCCESS，
     * 改动文件 0 个，报告里没有一个字解释 —— 用户看到的是一句谎话。
     * 只盯 CODE_CHANGE / BUG_FIX：只读盘点、纯 push、"只回复 OK"这类任务
     * 本来就不改文件，提醒它们才是误报。
     *
     * <p>有文件清单或有提交都算有改动：captureDelivery 是对着基线分支数的，
     * Agent 自己 commit 过的改动也会出现在清单里，不会因为工作区干净而漏计。
     */
    static String zeroChangeWarning(String taskType, String files, String commitSha) {
        boolean expectsCode = TaskType.CODE_CHANGE.equals(taskType) || TaskType.BUG_FIX.equals(taskType);
        if (!expectsCode) {
            return null;
        }
        boolean hasFiles = files != null && !files.isBlank();
        boolean hasCommit = commitSha != null && !commitSha.isBlank();
        if (hasFiles || hasCommit) {
            return null;
        }
        return "⚠ 这个任务要做的是「" + TaskType.label(taskType)
                + "」，但整个任务分支上没有检测到任何改动（没有文件变更，也没有提交）。"
                + "要么没有真正动手，要么改动落在了别处 —— 请核对后再决定要不要重派。";
    }

    /**
     * 给工作流引擎用的命令执行器。
     *
     * <p>超时与输出截断的细节都在 {@link #exec} 里，这里只做一次适配：
     * 引擎不该知道 {@code CmdResult} 这个内部类型。
     */
    private com.aihub.task.workflow.CommandRunner.Result runCommand(
            Path dir, List<String> command, int timeoutSeconds) {
        CmdResult r = exec(dir, command, timeoutSeconds);
        return new com.aihub.task.workflow.CommandRunner.Result(r.exit(), r.output());
    }

    /**
     * 取项目配置的构建/测试命令。没配返回 {@code null}。
     *
     * <p>命令串要交给 shell 执行：项目里配的是
     * {@code mvn -DskipTests compile} 这种人写的整句，
     * 直接当单个参数传给 ProcessBuilder 会去找名叫
     * {@code "mvn -DskipTests compile"} 的可执行文件。
     */
    private List<String> configuredCommand(HubTask task, boolean build) {
        if (task.getProjectId() == null) {
            return null;
        }
        HubProject p = projectMapper.selectById(task.getProjectId());
        if (p == null) {
            return null;
        }
        String raw = build ? p.getBuildCommand() : p.getTestCommand();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return List.of("/bin/bash", "-lc", raw.trim());
    }

    /**
     * 找真正能编译的目录：优先根目录，其次一级子目录。
     *
     * <p>只找一级 —— 多模块仓的 pom 就在 {@code pms-server/} 这种位置，
     * 再往下递归就该由项目配置显式指定了，靠猜会跑到不相关的地方去编译。
     *
     * <p>pom.xml 优先于 package.json：同一仓里前后端并存时
     * （pms-web 有 package.json、pms-server 有 pom.xml），
     * 用 pom 才能真的把编译跑起来；前端构建慢且容易因 node_modules
     * 缺失直接失败。
     */
    private Path findBuildModule(Path dir) {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        if (Files.exists(dir.resolve("pom.xml"))) {
            return dir;
        }
        Path npmRoot = Files.exists(dir.resolve("package.json")) ? dir : null;

        Path mavenChild = firstChildWith(dir, "pom.xml");
        if (mavenChild != null) {
            return mavenChild;
        }
        if (npmRoot != null) {
            return npmRoot;
        }
        return firstChildWith(dir, "package.json");
    }

    private Path firstChildWith(Path dir, String fileName) {
        try (var children = Files.list(dir)) {
            return children
                    .filter(Files::isDirectory)
                    .filter(c -> {
                        String n = c.getFileName().toString();
                        return !n.startsWith(".") && !n.equals("node_modules") && !n.equals("target");
                    })
                    .filter(c -> Files.exists(c.resolve(fileName)))
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            log.warn("扫描构建目录失败：{}", e.getMessage());
            return null;
        }
    }

    private record CmdResult(int exit, String output) {
    }

    private CmdResult exec(Path dir, List<String> cmd, int timeoutSeconds) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(dir.toFile());
            pb.redirectErrorStream(true);
            pb.environment().put("PATH", "/opt/apache-maven-3.9.9/bin:"
                    + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean done = p.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new CmdResult(-1, out + "\n[超时 " + timeoutSeconds + "s，已强制终止]");
            }
            return new CmdResult(p.exitValue(), out);
        } catch (IOException e) {
            return new CmdResult(-1, "无法执行 " + cmd + "：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CmdResult(-1, "等待被中断");
        }
    }

    private String diffStat(Path dir) {
        if (!Files.isDirectory(dir)) {
            return "-";
        }
        // 先问 git 这是不是一个仓库，而不是"跑一下看退出码"。
        //
        // 踩到的真实故障：原来是 `git status --porcelain | wc -l`，而管道的退出码
        // 取的是 wc 的（0），所以 git 失败照样算成功，输出里那行
        // "fatal: not a git repository..." 被当成文件数写进了 diff_stat ——
        // 页面上显示「改动文件 fatal: not a git repository (or any of the parent
        // directories): .git\n0 个」。任务明明失败了，却看起来像改动统计出了问题。
        if (!com.aihub.common.GitInfo.isRepo(dir.toString())) {
            return "不是 git 工作区，无法统计改动";
        }
        CmdResult r = exec(dir, List.of("git", "status", "--porcelain"), 30);
        if (r.exit != 0) {
            // 连原因都带出来：只说"无法统计"的话，用户还得自己去猜是权限、
            // 是索引锁、还是磁盘满。
            return "无法统计改动（" + oneLine(r.output) + "）";
        }
        int n = 0;
        for (String line : r.output.split("\n")) {
            if (!line.isBlank()) {
                n++;
            }
        }
        return "改动文件 " + n + " 个";
    }

    /** 把多行输出压成一行，用于拼进一句人能读的说明。 */
    private static String oneLine(String s) {
        if (s == null || s.isBlank()) {
            return "无输出";
        }
        String one = s.replace('\r', ' ').replace('\n', ' ').trim();
        return one.length() <= 120 ? one : one.substring(0, 120) + "…";
    }

    /**
     * 一个步骤因为等审批而挂起。
     *
     * <p>三件事必须一起做，少一件就会留下"看着在执行、实际没人推进"的任务：
     * <ol>
     *   <li>步骤退回 PENDING —— 批准之后 {@code selectNextReady} 才会再选中它；
     *       留在 RUNNING 的话，永远不会有下一步被取出来。
     *   <li>任务进 WAITING_APPROVAL 并记下单号 —— 这是"待审批"这个状态第一次
     *       真正被写入；此前它只存在于枚举里。
     *   <li>不收尾参战记录、不计失败、不触发重试 —— 挂起不是失败。
     * </ol>
     */
    private void suspendForApproval(HubTask task, TaskStep step, String approvalNo) {
        try {
            step.setStatus(TaskStep.PENDING);
            step.setRunId(step.getRunId());
            stepMapper.updateStatus(step.getId(), TaskStep.PENDING);
            taskMapper.setPendingApproval(task.getId(), approvalNo);
            task.setPendingApprovalNo(approvalNo);
            if (!TaskStatus.WAITING_APPROVAL.equals(TaskStatus.normalize(task.getStatus()))) {
                taskService.transition(task, TaskStatus.WAITING_APPROVAL);
            }
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "步骤 " + step.getSeq() + " 等待人工审批（" + approvalNo + "），批准后会自动从该步骤继续");
        } catch (RuntimeException e) {
            // 挂起本身写不进去时不能装作挂好了：否则任务会永远卡在 RUNNING，
            // 而当下的失败至少会出现在任务详情里，谁都能看见并点重试。
            log.warn("任务 {} 无法写入挂起状态：{}", task.getTaskNo(), e.getMessage());
            failTask(task, "等待审批时写入挂起状态失败：" + e.getMessage());
        }
    }

    /**
     * 审批有结果了，决定这个任务是继续跑还是收尾。
     *
     * <p>由 {@link #sweepApprovals()} 调用。失败原因里必须带上"审批被驳回"这样的字样，
     * 因为 {@code AutoRetryPolicy} 靠关键词判断"重跑没用" —— 否则每个被驳回的任务
     * 都会自动重试，再建一张同样会被驳回的单，无限循环。
     */
    public void onApprovalDecided(String approvalNo, String status) {
        HubTask task;
        try {
            task = taskMapper.selectAwaitingApproval().stream()
                    .filter(x -> approvalNo != null && approvalNo.equals(x.getPendingApprovalNo()))
                    .findFirst()
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("扫挂在审批单 {} 上的任务失败：{}", approvalNo, e.getMessage());
            return;
        }
        if (task == null) {
            return;
        }
        try {
            taskMapper.setPendingApproval(task.getId(), null);
        } catch (RuntimeException e) {
            log.warn("清理任务 {} 的挂起单号失败：{}", task.getTaskNo(), e.getMessage());
            return;
        }

        boolean approved = "APPROVED".equals(status);
        if (approved) {
            try {
                taskService.transition(task, TaskStatus.QUEUED);
                taskService.log(task.getId(), TaskLog.TYPE_STATE,
                        "审批通过（" + approvalNo + "），任务重新入队，从挂起的步骤继续");
                dispatchNow(taskMapper.selectById(task.getId()));
            } catch (RuntimeException e) {
                log.warn("审批通过后重新入队任务 {} 失败：{}", task.getTaskNo(), e.getMessage());
                failTask(task, "审批已通过，但重新入队失败：" + e.getMessage());
            }
            return;
        }

        // 过期单独处理：它不是"被驳回"，是"没人看见"。
        //
        // 修复前这里和驳回走同一条路 —— 直接把任务判失败。而库里 19 张单里 11 张是
        // 过期：审批默认 30 分钟失效，半夜跑的任务几乎必然过期，于是"没人及时点一下"
        // 被记成了"任务失败"。用户第二天看到的是一个失败任务，里面的改动、
        // 已完成的步骤、待确认的成果全被判死 —— 而这些明明都还在。
        //
        // 改成暂停：状态可续、进度保留、点「继续」就能接着跑。
        // 不改成自动重排，是因为重排会立刻再撞同一道门、再建一张新单，
        // 变成"每 30 分钟生成一张过期单"的机器。
        if ("EXPIRED".equals(status)) {
            try {
                taskService.transition(task, TaskStatus.PAUSED);
                taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "审批单 " + approvalNo + " 已过期（有效期内没有人处理），任务已暂停。"
                                + "进度和改动都还在，确认后点「继续」即可接着跑");
            } catch (RuntimeException e) {
                log.warn("审批过期后暂停任务 {} 失败：{}", task.getTaskNo(), e.getMessage());
                failTask(task, "审批过期（" + approvalNo + "），且无法转为暂停：" + e.getMessage());
            }
            return;
        }

        // 驳回 / 取消：两种都不该自动重试，原因文案要让 AutoRetryPolicy 认出来
        String reason = switch (status == null ? "" : status) {
            case "REJECTED" -> "审批被驳回（" + approvalNo + "），需要人工确认后再处理";
            default -> "审批已取消（" + approvalNo + "）";
        };
        failTask(task, reason);
    }

    /**
     * 扫一遍所有在等审批的任务（每 10 秒）。
     *
     * <p>为什么不靠审批模块回调：回调要求审批模块知道调度器，那是反向依赖
     * （hub-approval 已经依赖 hub-agent）。轮询一张只有几行的表，
     * 代价可以忽略，依赖图保持单向。
     *
     * @return 本轮处理的条数，便于测试断言与排障
     */
    @Scheduled(fixedDelay = 10_000, initialDelay = 20_000)
    public int sweepApprovals() {
        List<HubTask> waiting;
        try {
            waiting = taskMapper.selectAwaitingApproval();
        } catch (RuntimeException e) {
            log.warn("扫描等待审批的任务失败（下轮重试）：{}", e.getMessage());
            return 0;
        }
        if (waiting.isEmpty()) {
            return 0;
        }
        com.aihub.common.ApprovalDesk desk = approvalDeskProvider == null
                ? null : approvalDeskProvider.getIfAvailable();
        if (desk == null) {
            return 0;
        }
        int handled = 0;
        for (HubTask t : waiting) {
            String no = t.getPendingApprovalNo();
            String status = desk.statusOf(no);
            // null = 查不到（还没写进库 / 库抖动）。既不能当通过也不能当驳回，
            // 保持等待比猜一个结果安全 —— 猜错会把用户正在等的事做掉。
            if (status == null || "PENDING".equals(status)) {
                continue;
            }
            onApprovalDecided(no, status);
            handled++;
        }
        return handled;
    }

    private void markStepFailed(TaskStep step, String reason) {
        if (step == null) {
            return;
        }
        step.setStatus(TaskStep.FAILED);
        // 原因由调用方带进来。以前是去读一个成员变量，那个成员变量会被
        // 另一个并发跑着的任务覆盖，于是这里写下的失败原因可能是别人的。
        step.setErrorMessage(safe(reason, "未取得执行结果"));
        step.setFinishedAt(java.time.LocalDateTime.now());
        stepMapper.updateById(step);
    }

    private void failTask(HubTask task, String reason) {
        try {
            HubTask fresh = taskMapper.selectById(task.getId());
            if (fresh != null && !TaskStatus.terminal(TaskStatus.normalize(fresh.getStatus()))) {
                fresh.setErrorMessage(truncate(reason, 4000));
                fresh.setFinishedAt(java.time.LocalDateTime.now());
                taskMapper.updateById(fresh);
                taskMapper.transition(fresh.getId(), TaskStatus.normalize(fresh.getStatus()), TaskStatus.FAILED);
                // 内存对象也要跟上。transition 是直接打库的条件 UPDATE，不回写实体，
                // 所以 fresh.getStatus() 此刻还是 QUEUED —— 而下面抓交付物之后还有一次
                // updateById(fresh)，那一次会把 QUEUED 原样写回去，等于把刚置的 FAILED 抹掉。
                // 实测后果：任务在库里变回 QUEUED，调度器 5 秒后又把它领出来、又失败、
                // 又写回 QUEUED —— 死循环，每轮都刷一条"任务失败"日志，永远停不下来。
                fresh.setStatus(TaskStatus.FAILED);
                taskService.log(fresh.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_ERROR, "任务失败：" + reason);
                // 失败路径同样要把参战记录收尾，否则页面显示"执行中"而任务已失败
                taskAgentMapper.selectByTask(fresh.getId()).forEach(ta -> {
                    if (TaskAgent.STATUS_RUNNING.equals(ta.getStatus())
                            || TaskAgent.STATUS_ASSIGNED.equals(ta.getStatus())) {
                        taskAgentMapper.updateStatus(ta.getId(), TaskAgent.STATUS_FAILED);
                    }
                });
                AgentRegistry a = fresh.getPrimaryAgentId() == null
                        ? null : agentMapper.selectById(fresh.getPrimaryAgentId());
                updateAgentStats(a, false);

                // 先尝试自动重试。重试成功时任务回到队列，就不再广播失败 ——
                // 否则微信那头先收到"失败了"，几秒后又收到"成功"，用户会以为系统在抽风。
                if (autoRetry(fresh, reason)) {
                    return;
                }

                // 失败也要把改动落地。修的是用户实测的那一幕：
                // TASK-10135 真的改了 9 个文件、提交在 20aab8f 上，详情页却写着
                // 「改动文件 0 个」，而那份改动孤零零躺在 task/wx-2-1796… 上，
                // 既没合并、页面上也没有任何地方能看到它。
                //
                // 根因是 captureDelivery 只在成功路径被调用过，failTask 从来不抓，
                // 于是 diff_stat 停在三处来源里最粗的那一处：验收阶段的
                // `git status --porcelain` 计数 —— 而 Agent 已经自己 commit 过，
                // 工作区是干净的，数出来就是 0。
                //
                // 顺序刻意放在 autoRetry 之后：还在重试说明任务没定型，
                // 这时候提交半成品会在任务分支上叠出一串噪音提交，
                // 下一个接手的 Agent 还得先读懂它们再动手。
                Capture capt = captureDelivery(fresh, fresh.getWorktreePath(), a, null);
                boolean touched = false;
                if (capt != null && capt.diffStat() != null) {
                    fresh.setDiffStat(capt.diffStat());
                    touched = true;
                }
                MergeOutcome merged = landFailedWork(fresh, fresh.getWorktreePath(), capt);
                String landed = landedText(capt, merged);
                String finalReason = landed == null ? reason : truncate(reason + "\n\n" + landed, 4000);
                if (landed != null) {
                    fresh.setErrorMessage(finalReason);
                    touched = true;
                }
                // 上面只改了内存里的对象，必须落一次库；否则 diff_stat 和补出来的
                // "改动在哪" 都只活在这个方法里，页面照样显示旧的「改动文件 0 个」。
                if (touched) {
                    taskMapper.updateById(fresh);
                }
                publishOutcome(fresh, TaskStatus.FAILED, null, finalReason, a);
                // 失败也要写记忆：下次同一个 Agent 被派到同类活之前，
                // "它上次在这类任务上是怎么挂的"是最有用的一句话。
                // 自动重试的分支上面已经 return 了，所以这里记的是"最终失败"。
                rememberOutcome(fresh, a, TaskStatus.FAILED, finalReason,
                        null, capt == null ? null : capt.diffStat());
            }
        } catch (RuntimeException e) {
            log.warn("标记任务失败时出错：{}", e.getMessage());
        }
    }

    /**
     * 按 {@code dispatch.retry.max} 自动把失败的任务放回队列。
     *
     * <p>只对"再试一次可能会好"的失败生效。Agent 被删、没有可调度 Agent 这类
     * 原因不会因为多跑两遍而自愈，重试只会白烧两次执行时间和两次编译。
     *
     * @return true 表示已重新入队，调用方不要再当作终态处理
     */
    private boolean autoRetry(HubTask fresh, String reason) {
        int max = maxAutoRetry();
        if (!com.aihub.task.dispatch.AutoRetryPolicy.shouldRetry(max, fresh.getRetryCount(), reason)) {
            taskService.log(fresh.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    com.aihub.task.dispatch.AutoRetryPolicy.explain(max, fresh.getRetryCount(), reason));
            return false;
        }
        try {
            // 换一个没在这个任务上失败过的 Agent。换不了（只有它一个可用）就保持原样，
            // 换将失败不能导致任务彻底不重试。
            try {
                AgentRegistry swapped = taskService.switchToUntriedAgent(fresh);
                if (swapped != null) {
                    log.info("任务 {} 重试换将：{}", fresh.getTaskNo(), swapped.getAgentKey());
                }
            } catch (RuntimeException e) {
                log.warn("重试换将失败，用原 Agent 继续：{}", e.getMessage());
            }
            // retry() 内部会 bumpRetry、把失败步骤重置为 PENDING、清空上一轮错误、
            // 迁回 QUEUED 并记日志。复用它而不是在这里手写一遍状态机，
            // 免得"手动重试"和"自动重试"两条路径逐渐长出差异。
            HubTask retried = taskService.retry(fresh.getTaskNo());
            taskService.log(fresh.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "已自动重新入队（第 " + retried.getRetryCount() + "/" + max + " 次），"
                            + "上次失败原因：" + truncate(reason, 500));
            log.info("任务 {} 失败后自动重试（第 {}/{} 次）", fresh.getTaskNo(), retried.getRetryCount(), max);
            return true;
        } catch (RuntimeException e) {
            // 自动重试失败不能连带把任务卡住 —— 原样当作普通失败收尾。
            log.warn("自动重试失败，按普通失败处理：{}", e.getMessage());
            return false;
        }
    }

    /**
     * 广播任务终态。
     *
     * <p><b>为什么放在 finally 之前、每一条出口都单独调</b>：这里刻意不用 try/finally
     * 包住整个 runTask —— 如果放到 finally 里，那么"任务被取消后提前 return"的路径
     * 也会发一次事件，而取消本身由用户操作触发、不需要回报。宁可多写三处调用，
     * 也要让"什么情况下会打扰用户"是可读的。
     *
     * <p>异常必须吞掉：回报用户失败不能反过来影响任务本身的收尾状态。
     */
    private void publishOutcome(HubTask task, String status, String summary, String error,
                                AgentRegistry agent) {
        try {
            HubTask fresh = taskMapper.selectById(task.getId());
            Long conversationId = fresh == null ? task.getConversationId() : fresh.getConversationId();
            // 这里过去是 conversationId == null 就直接 return，即"Web 端建的任务不回报"。
            // 现在网页对话里小明自己派的活也要把结果收回去（那条关联记在
            // hub-channel 的 WebTaskLink 里，不在这个字段上），所以必须让它照发。
            // 真正该不该发由监听者判断：TaskOutcomeNotifier 拿到事件后，
            // 渠道任务按 conversationId 找会话，Web 任务去 WebTaskLink 里找，
            // 两边都没有就什么都不做。
            events.publishEvent(new TaskOutcomeEvent(
                    task.getId(),
                    fresh == null ? task.getTaskNo() : fresh.getTaskNo(),
                    fresh == null ? task.getTitle() : fresh.getTitle(),
                    status,
                    summary,
                    error,
                    conversationId,
                    agent == null ? null : agent.getDisplayName()));
        } catch (RuntimeException e) {
            log.warn("广播任务终态失败（不影响任务状态）：{}", e.getMessage());
        }
    }

    /**
     * 把"这次干了什么"写进记忆的任务层 / Agent 层 / 项目层 / 系统层（S10）。
     *
     * <p><b>为什么必须挂在这里</b>：{@code hub_memory} 有五层，读取路径（拼系统提示词时
     * {@code MemoryService.recall}）对另外四层一直是有代码的，但修复前只有用户层有写入方 ——
     * 那四层在库里恒为 0 条，读得到、没人写，等于从来没生效过。用户看到的症状是
     * "它每次都不记得这个项目怎么构建、上次那个坑踩过"。
     *
     * <p>整体吞异常：记忆是锦上添花，写不进去必须只留一条 warn ——
     * 绝不能因为"没记住"把一个真干成了活的任务判成失败。
     */
    private void rememberOutcome(HubTask task, AgentRegistry agent, String outcome,
                                 String detail, ReviewPlanner.Outcome review, String diffStat) {
        com.aihub.common.MemoryWriter writer = memoryWriterProvider == null
                ? null : memoryWriterProvider.getIfAvailable();
        if (writer == null || !writer.available()) {
            return;
        }
        try {
            // 任务层写全文摘要：下次同一个任务被重试或追问时，"上一轮发生了什么"直接可读
            TaskMemoryRecorder.recordTask(writer, task, outcome, detail, review, diffStat);
            // Agent 层只写一句战绩：调度打分之外还要有"这个 Agent 在这类活上什么表现"
            TaskMemoryRecorder.recordAgent(writer, task,
                    agent == null ? null : agent.getAgentKey(),
                    agent == null ? null : agent.getDisplayName(),
                    outcome, detail, diffStat);
            // 项目层写"最近交付"：换一个任务来的时候，能知道这个项目上次改到哪
            TaskMemoryRecorder.recordProject(writer, task, projectNameOf(task), outcome, diffStat);
            // 系统层写"最近一次收尾"：它进每一次系统提示词，所以是摘要不是流水
            TaskMemoryRecorder.recordSystem(writer, task, outcome,
                    TaskStatus.SUCCESS.equals(outcome) ? null : detail);
        } catch (RuntimeException e) {
            log.warn("写任务记忆失败（不影响任务状态）：{}", e.getMessage());
        }
    }

    /** 项目名只在写记忆时用，查不到就算了 —— 名字缺失不该让这次写入失败。 */
    private String projectNameOf(HubTask task) {
        if (task == null || task.getProjectId() == null) {
            return null;
        }
        try {
            var p = projectMapper.selectById(task.getProjectId());
            return p == null ? null : p.getName();
        } catch (RuntimeException e) {
            log.debug("查项目名失败（写记忆用）：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 任务基线分支：项目配置里的默认分支。
     *
     * <p>拿它当交付物的 diff 基线。取不到就返回 null，{@code collect} 会自动
     * 退回"只看索引"的老行为 —— 一个猜错的分支会把别人几百个文件算到这个任务头上。
     */
    private String defaultBranchOf(Long projectId) {
        if (projectId == null) {
            return null;
        }
        try {
            var p = projectMapper.selectById(projectId);
            String b = p == null ? null : p.getDefaultBranch();
            return b == null || b.isBlank() ? null : b;
        } catch (RuntimeException e) {
            log.debug("查项目默认分支失败（算交付物基线用）：{}", e.getMessage());
            return null;
        }
    }

    /** 更新 Agent 累计成功率，供下次调度打分使用。 */
    private void updateAgentStats(AgentRegistry agent, boolean success) {
        if (agent == null) {
            return;
        }
        try {
            if (success) {
                agent.setSuccessCount((agent.getSuccessCount() == null ? 0 : agent.getSuccessCount()) + 1);
            } else {
                agent.setFailCount((agent.getFailCount() == null ? 0 : agent.getFailCount()) + 1);
            }
            agent.setLastHeartbeatAt(java.time.LocalDateTime.now());
            agentMapper.updateById(agent);
        } catch (RuntimeException e) {
            log.warn("更新 Agent 统计失败：{}", e.getMessage());
        }
    }

    /**
     * 让派发阶段挑出的复核者独立看一遍改动。
     *
     * <p>刻意做成"尽力而为"：复核者起不来、跑挂、超时，都只记日志并把原因写进报告，
     * 不让任务因此失败。
     *
     * <p><b>但"复核者明确说有问题"例外</b>：那种情况返回
     * {@link ReviewPlanner.Verdict#REJECT}，由调用方决定是否把任务判成失败。
     * 两者的区别是"复核没做成"与"复核做成了且结论是否决"—— 前者是我们这侧的问题，
     * 不该让用户的任务背锅；后者是复核的结论，必须算数，否则复核就只是装饰。
     *
     * @return 复核结论（含失败原因）；无需复核或没派成功时返回
     *         {@link ReviewPlanner.Outcome#none(String)}
     */
    private ReviewPlanner.Outcome runReview(HubTask task, String cwd, BuildOutcome bo) {
        ReviewPlanner.Plan plan;
        try {
            List<TaskAgent> participants = taskAgentMapper.selectByTask(task.getId());
            plan = ReviewPlanner.plan(task, participants, bo.result(), bo.testResult());
            if (plan == null) {
                // 跳过也要留痕。实测 TASK-10106 是 MEDIUM 任务、也成功了，
                // 却一条复核记录都没有 —— 原因是只有一个候选 Agent，挑不出第二个人。
                // 当时页面上看不出任何异常，事后也无从得知"这次为什么没复核"。
                String why = ReviewPlanner.explainSkip(task, participants);
                if (why != null) {
                    taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN, why);
                }
                return ReviewPlanner.Outcome.none(null);
            }
        } catch (RuntimeException e) {
            log.warn("任务 {} 准备复核时出错，跳过复核：{}", task.getTaskNo(), e.toString());
            return ReviewPlanner.Outcome.none("（准备复核时出错：" + e.getMessage() + "）");
        }
        AgentRegistry reviewer = agentMapper.selectById(plan.agentId());
        if (reviewer == null) {
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "复核者已被删除，跳过复核");
            return ReviewPlanner.Outcome.none("（复核者已被删除，跳过复核）");
        }
        if (!AgentStatus.dispatchable(reviewer.getStatus())) {
            // 复核者忙着别的任务时不排队等它——那会把已经做完的任务卡在这里。
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "复核者 " + reviewer.getDisplayName() + " 当前为"
                            + AgentStatus.label(reviewer.getStatus()) + "，本次跳过复核");
            return ReviewPlanner.Outcome.none("（复核者 " + reviewer.getDisplayName()
                    + " 当前为" + AgentStatus.label(reviewer.getStatus()) + "，本次跳过复核）");
        }

        TaskAgent record = taskAgentMapper.selectByTaskAndRole(task.getId(), TaskAgent.ROLE_REVIEWER)
                .stream().findFirst().orElse(null);
        try {
            taskService.log(task.getId(), TaskLog.TYPE_STATE,
                    "开始复核：由 " + reviewer.getDisplayName() + "（" + reviewer.getAgentKey() + "）独立检查改动");
            var session = executionService.createSession(reviewer.getAgentKey(), cwd,
                    "任务 " + task.getTaskNo() + " 复核");
            if (record != null) {
                taskAgentMapper.updateSession(record.getId(), session.getId());
                taskAgentMapper.updateStatus(record.getId(), TaskAgent.STATUS_RUNNING);
            }
            AgentRun run = executionService.startRun(session.getSessionKey(), plan.prompt(),
                    task.getId(), task.getTaskNo());
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, "已下发复核：" + run.getRunNo());
            RunWait wait = awaitRun(run.getId(), stepTimeoutMs());
            AgentRun finished = wait.run();

            // 复核也等得到超时：说清超时并叫停，按"复核未完成"处理（不算否决 ——
            // 复核者自己没跑完，不代表执行者的改动有问题）。
            if (wait.timedOut()) {
                try {
                    executionService.cancel(run.getId());
                } catch (RuntimeException ce) {
                    log.warn("复核超时后叫停失败：{}", ce.getMessage());
                }
                if (record != null) {
                    taskAgentMapper.updateStatus(record.getId(), TaskAgent.STATUS_FAILED);
                }
                String why = stepTimeoutReason(stepTimeoutMs(),
                        finished == null ? null : finished.getStatus(), run.getId());
                taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "复核超时：" + why);
                return ReviewPlanner.Outcome.none("（复核超时未完成：" + why + "）");
            }

            boolean ok = finished != null && AgentRun.STATUS_SUCCESS.equals(finished.getStatus());
            if (record != null) {
                taskAgentMapper.updateStatus(record.getId(),
                        ok ? TaskAgent.STATUS_DONE : TaskAgent.STATUS_FAILED);
            }
            if (!ok) {
                String why = finished == null ? "未取得复核结果"
                        : safe(finished.getError(), safe(finished.getStopReason(), "复核未成功"));
                taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "复核未完成：" + why);
                return ReviewPlanner.Outcome.none("（复核未完成：" + why + "）");
            }
            String text = safe(finished.getOutput(), "").trim();
            if (text.isBlank()) {
                taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "复核者没有给出结论，按未给出结论处理");
                return ReviewPlanner.Outcome.none("（复核者没有给出结论）");
            }
            ReviewPlanner.Verdict verdict = ReviewPlanner.parse(text);
            // 判定写进日志：报告里有一段自由文本，但"算不算通过"必须是一句话，
            // 否则事后翻报告只能靠人重新读一遍模型输出。
            taskService.log(task.getId(),
                    verdict.blocking() ? TaskLog.TYPE_STATE : TaskLog.TYPE_AGENT,
                    verdict.blocking() ? TaskLog.LEVEL_WARN : TaskLog.LEVEL_INFO,
                    "复核完成，判定 " + verdict.label() + "（结论 " + text.length() + " 字）");
            return new ReviewPlanner.Outcome(text, verdict);
        } catch (RuntimeException e) {
            if (record != null) {
                taskAgentMapper.updateStatus(record.getId(), TaskAgent.STATUS_FAILED);
            }
            log.warn("任务 {} 复核失败：{}", task.getTaskNo(), e.toString());
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "复核异常，已跳过：" + e.getMessage());
            return ReviewPlanner.Outcome.none("（复核异常，已跳过：" + e.getMessage() + "）");
        }
    }

    private String buildResultSummary(HubTask task, AgentRegistry agent, AgentRun lastRun, BuildOutcome bo,
                                      ReviewPlanner.Outcome review, Capture capt, MergeOutcome merged) {
        StringBuilder sb = new StringBuilder();
        sb.append("任务 ").append(task.getTaskNo()).append(" 由 ").append(agent.getDisplayName())
                .append("（").append(agent.getAgentKey()).append("）执行完成。\n");
        sb.append("步数：").append(stepMapper.countByTask(task.getId()))
                .append("，成功 ").append(stepMapper.countSuccess(task.getId())).append("。\n");
        if (lastRun != null) {
            // 这里是「最后那一步这轮动了几个文件」，不是整个任务的工作区合计。
            // 两者经常不等（实测 TASK-10115：本轮 2 个、工作区合计 3 个，
            // 因为前一步也改过一个文件），而原来两行都写"改动"，
            // 报告里出现两个不同的数字却不解释，读的人只会以为算错了。
            sb.append("本轮运行：").append(nz(lastRun.getFilesChanged())).append(" 个文件（+")
                    .append(nz(lastRun.getAddedLines())).append("/-")
                    .append(nz(lastRun.getDeletedLines())).append("）。\n");
        }
        sb.append("编译：").append(bo.result()).append("；测试：").append(bo.testResult())
                .append("；工作区合计：").append(capt != null && capt.diffStat() != null
                        ? capt.diffStat() : bo.diffStat()).append("。\n");
        if (capt != null && capt.files() != null && !capt.files().isBlank()) {
            sb.append("改动清单：\n").append(truncate(capt.files().trim(), 1200)).append('\n');
        }
        if (capt != null) {
            if (capt.commitSha() != null) {
                sb.append("本地提交：").append(capt.commitSha(), 0,
                        Math.min(8, capt.commitSha().length()))
                        .append("（只提交到任务分支，没有 push）\n");
            } else if (capt.commitNote() != null && !capt.commitNote().isBlank()) {
                sb.append("本地提交：未提交 —— ").append(capt.commitNote()).append('\n');
            }
        }
        // 合并结果单独一行。它是"成果到底进没进主干"的唯一答案，
        // 而修复前这一行根本不存在 —— 用户只能从"任务成功"去猜，猜错的概率是 100%。
        if (merged != null) {
            sb.append("合并回默认分支：");
            switch (merged.status() == null ? "" : merged.status()) {
                case "MERGED" -> sb.append("已合并（").append(merged.note()).append("）\n");
                case "FAILED" -> sb.append("未成功 —— ").append(merged.note())
                        .append("。改动仍在任务分支上，确认后可以手工合并\n");
                default -> sb.append("未执行 —— ").append(merged.note())
                        .append("；改动在任务分支 task/").append(taskNoOfWorktree(task)).append(" 上\n");
            }
        }
        // 改代码的任务交了白卷：报告里必须有一行点出来，不能只靠 diffStat 那个
        // 数字让用户自己发现矛盾（TASK-10006 就是这么溜过去的）。
        String zero = zeroChangeWarning(task.getTaskType(),
                capt == null ? null : capt.files(), capt == null ? null : capt.commitSha());
        if (zero != null) {
            sb.append('\n').append(zero).append('\n');
        }
        if (lastRun != null && lastRun.getOutput() != null && !lastRun.getOutput().isBlank()) {
            sb.append("\nAgent 结论：").append(truncate(lastRun.getOutput().trim(), 1500));
        }
        if (review != null && review.text() != null && !review.text().isBlank()) {
            // 印判定而不是只印原文：报告里那段自由文本要读一遍才知道结论，
            // 而"这次复核算不算过"应该一眼能看到。
            sb.append("\n\n独立复核（").append(review.verdict().label()).append("）：")
                    .append(truncate(review.text().trim(), 1500));
        }
        return sb.toString();
    }

    /**
     * 抓取并落库交付物，成功后按配置留一个本地提交。
     *
     * <p>整体 best-effort：任何一步失败都只写日志与 {@code diffStat}，
     * <b>不改任务状态</b>。理由是任务成功与否已经由编译和测试客观判定过了，
     * 汇报环节失败不能让结论反过来。
     *
     * @return 抓取结果，供执行报告引用；拿不到交付物服务时返回 null
     */
    private Capture captureDelivery(HubTask task, String cwd, AgentRegistry agent, AgentRun lastRun) {
        TaskDeliveryService svc = deliveryServiceProvider == null
                ? null : deliveryServiceProvider.getIfAvailable();
        if (svc == null) {
            return null;
        }
        Path dir = Path.of(cwd == null ? "" : cwd);
        if (!Files.isDirectory(dir)) {
            return new Capture(null, null, null, "工作区目录不存在：" + cwd);
        }
        try {
            // 基线 = 项目默认分支。Agent 有时会自己在工作区里 git commit，
            // 那样 git status 是干净的、只看索引就会得出「改动文件 0 个」。
            // 实测 TASK-10120 就是这样：改了三个文件、提交了两次，交付物却是空的。
            String baseRef = defaultBranchOf(task.getProjectId());
            TaskDeliveryService.Changes changes = svc.collect(dir, baseRef);
            if (changes.note() != null && !changes.note().isBlank()) {
                taskService.log(task.getId(), TaskLog.TYPE_BUILD, TaskLog.LEVEL_WARN,
                        "交付物抓取不完整：" + changes.note());
            }
            taskService.log(task.getId(), TaskLog.TYPE_BUILD,
                    "改动清单：" + changes.files()
                            + "（+" + changes.addedLines() + "/-" + changes.deletedLines() + "）"
                            + (changes.truncated() ? "，diff 已截断" : ""));

            TaskDeliveryService.Commit commit = null;
            String commitNote = null;
            // Agent 自己提交过的那些提交。它们的改动已经在 changes 里了（相对基线算的），
            // 但"提交 sha"这一栏不能空着 —— 用户要能直接 checkout 到那个点。
            List<String> ownCommits = svc.commitsSince(dir, baseRef);
            if (svc.allowLocalCommit(task.getProjectId())) {
                if (changes.hasChanges()) {
                    // agent 可能为 null：失败路径上主执行 Agent 可能已经被删掉了。
                    // 这里退化成"未知"，而不是让一次抓取因为拼一句提交信息而整体作废。
                    String who = agent == null ? "unknown" : agent.getAgentKey();
                    String msg = "task " + task.getTaskNo() + " by " + who
                            + ": " + truncate(task.getTitle(), 120);
                    commit = svc.commitLocally(dir, msg);
                    commitNote = commit.committed() ? null : commit.message();
                } else if (!ownCommits.isEmpty()) {
                    commitNote = "Agent 已自行提交 " + ownCommits.size() + " 次，无需重复提交";
                } else {
                    commitNote = "没有改动";
                }
            } else {
                commitNote = "项目配置不允许本地提交";
            }
            // Agent 自己提交过、而我们没有新提交时，把它的提交记成任务的交付提交。
            // 记最新的那个：它包含前面所有提交的改动，是"这一刻的成果"。
            if ((commit == null || !commit.committed()) && !ownCommits.isEmpty()) {
                String[] parts = ownCommits.get(0).split("\t", 2);
                commit = new TaskDeliveryService.Commit(parts[0],
                        parts.length > 1 ? parts[1] : null);
                taskService.log(task.getId(), TaskLog.TYPE_BUILD,
                        "Agent 已在工作区自行提交 " + ownCommits.size() + " 次，"
                                + "取最新一次 " + parts[0].substring(0, 8) + " 作为交付提交");
            }
            if (commit != null && commit.committed()) {
                taskService.log(task.getId(), TaskLog.TYPE_BUILD,
                        "已创建本地提交 " + commit.sha() + "（仅任务分支，未 push）");
                taskMapper.setCommitSha(task.getId(), commit.sha());
                task.setCommitSha(commit.sha());
            } else if (commitNote != null) {
                taskService.log(task.getId(), TaskLog.TYPE_BUILD,
                        TaskLog.LEVEL_WARN, "未创建本地提交：" + commitNote);
            }

            svc.save(task, changes, commit);
            String stat = changes.hasChanges()
                    ? changes.summaryText() + (commit != null && commit.committed()
                            ? "，已本地提交 " + commit.sha().substring(0, 8) : "")
                    : "改动文件 0 个";
            return new Capture(changes.files(), stat, commit == null ? null : commit.sha(), commitNote);
        } catch (RuntimeException e) {
            log.warn("任务 {} 抓取交付物失败：{}", task.getTaskNo(), e.getMessage());
            taskService.log(task.getId(), TaskLog.TYPE_BUILD, TaskLog.LEVEL_WARN,
                    "交付物抓取失败：" + e.getMessage());
            return new Capture(null, null, null, "抓取失败：" + e.getMessage());
        }
    }

    /** 交付物抓取摘要，供执行报告引用。 */
    record Capture(String files, String diffStat, String commitSha, String commitNote) {
    }

    /**
     * 把任务的改动合并回<b>项目配置里填的默认分支</b>。
     *
     * <p><b>修的是什么</b>：修复前全仓没有任何合并代码 —— 任务"成功"之后，改动停在
     * {@code ~/ai-hub/worktrees/<slug>} 的 {@code task/<slug>} 分支上，而那个分支
     * 还会被 {@code WorktreeService.remove} 里的 {@code git branch -D} 无条件删掉。
     * 于是成果和分支一起消失，用户手里只剩一句「改动文件 3 个」。
     *
     * <p><b>为什么目标分支取自项目配置</b>：需求原文是"合并回项目管理里填写的本地分支"。
     * 各项目填的并不一样（master / main / v2.x 都见过），写死任何一个都会在别的项目上
     * 合错地方 —— 而界面上还会写着"已合并"。
     *
     * <p><b>为什么这个开关默认开着</b>：一开始的默认值是 false，理由是"合并会真的改变
     * 主工作副本的 HEAD，那必须是人开的开关"——这话本身没错，但实测发现
     * {@code hub_project_config} 表根本是空的，于是每个成功任务都记 SKIPPED，
     * 这条链路一次都没走通过。**一个更安全的默认值如果让功能在默认配置下永远不生效，
     * 那它保护的不是用户而是空洞。** 现在没配过就算允许（{@code c == null || c.asBoolean()}），
     * 但读配置抛异常时仍然拒绝——拿不准的时候不要动别人的仓库。
     *
     * <p>整体 best-effort：合并失败不改任务状态。任务是否成功由编译和测试判定过了，
     * 而"合不进去"（目标分支上有别人的新提交）是需要人看一眼的正常情况，
     * 不构成把一次真干成了活的执行判死。失败会如实记进 {@code merge_status}。
     */
    private MergeOutcome mergeBackToDefault(HubTask task, String cwd, Capture capt) {
        // 没有提交就没有可合的东西。这一步先挡掉，避免在正常情况下天天产生
        // 「任务分支不存在」这类噪音 —— 那个错误只在真出问题（分支被手工删了）时才有意义。
        if (capt == null || capt.commitSha() == null || capt.commitSha().isBlank()) {
            return skip(task, "没有可合并的提交");
        }
        return doMerge(task, cwd, false);
    }

    /**
     * 合并的实际动作。
     *
     * @param manual 是不是人点的。人点的不受 {@code allowMergeMain} 约束 ——
     *               那个开关管的是"别自动替我合并"
     */
    private MergeOutcome doMerge(HubTask task, String cwd, boolean manual) {
        try {
            if (!manual) {
                TaskDeliveryService svc = deliveryServiceProvider == null
                        ? null : deliveryServiceProvider.getIfAvailable();
                if (svc != null && !svc.allowMergeMain(task.getProjectId())) {
                    return skip(task, "项目配置未开启「允许自动合并回默认分支」，可以在这里手动合并");
                }
            }
            com.aihub.common.WorktreeRemover wt = worktreeRemoverProvider == null
                    ? null : worktreeRemoverProvider.getIfAvailable();
            if (wt == null) {
                return skip(task, "当前环境没有 git 实现");
            }
            if (cwd == null || cwd.isBlank()) {
                return skip(task, "任务没有记录工作区路径，找不到要合并的分支");
            }
            // 只合我们自己的 worktree。用户手工指定 cwd（直接在他的工作副本里跑）时
            // 绝不能合并 —— 那等于替他改他自己正在用的目录。
            if (!wt.managed(cwd)) {
                return skip(task, "工作区不是本系统创建的 worktree，不做合并");
            }
            HubProject project = task.getProjectId() == null
                    ? null : projectMapper.selectById(task.getProjectId());
            if (project == null) {
                return skip(task, "任务没有关联项目，不知道该合并回哪里");
            }
            String repoPath = project.getLocalPath();
            if (repoPath == null || repoPath.isBlank()) {
                return skip(task, "项目没有填写本地路径：" + project.getName());
            }
            String target = project.getDefaultBranch();
            if (target == null || target.isBlank()) {
                return skip(task, "项目没有填写默认分支：" + project.getName());
            }

            // worktree 目录名是建它时的 slug（web-1-1733…），不是 TASK-10115。
            // 拿任务号去合会报"分支不存在"—— 这与 WorktreeRecycler 里的取法必须一致。
            String slug = Path.of(cwd).getFileName().toString();
            taskService.log(task.getId(), TaskLog.TYPE_STATE,
                    "开始合并：" + "task/" + slug + " → " + target + "（项目 " + project.getName() + "）");

            com.aihub.common.WorktreeRemover.MergeResult r =
                    wt.mergeBack(repoPath, slug, target);
            if (r.merged()) {
                String sha = com.aihub.common.GitInfo.headSha(repoPath);
                taskMapper.setMergeResult(task.getId(), "MERGED", sha, r.message(),
                        java.time.LocalDateTime.now());
                taskService.log(task.getId(), TaskLog.TYPE_STATE, r.message());
                return new MergeOutcome("MERGED", r.message());
            }
            // 没合上：如实记下来。用户看到的必须是"改动还在任务分支上"，
            // 而不是一个看起来一切正常的成功任务。
            taskMapper.setMergeResult(task.getId(), "FAILED", null, r.message(),
                    java.time.LocalDateTime.now());
            taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                    "未能合并回 " + target + "：" + r.message());
            return new MergeOutcome("FAILED", r.message());
        } catch (RuntimeException e) {
            log.warn("任务 {} 合并回默认分支失败：{}", task.getTaskNo(), e.getMessage());
            try {
                taskMapper.setMergeResult(task.getId(), "FAILED", null,
                        truncate(e.getMessage(), 400), java.time.LocalDateTime.now());
                taskService.log(task.getId(), TaskLog.TYPE_STATE, TaskLog.LEVEL_WARN,
                        "合并回默认分支出错：" + e.getMessage());
            } catch (RuntimeException ignored) {
                // 记不下来也不能让收尾流程挂掉
            }
            return new MergeOutcome("FAILED", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 失败任务：把改动"落地"到人能看见、能取用的地方。
     *
     * <p><b>为什么失败不自动合并</b>：合并会真的改写用户主工作副本的 HEAD。成功的任务
     * 合并，是因为编译、测试、复核都过了；失败任务的改动<b>恰恰是没过验收的那份</b>
     * （TASK-10135 就是这样：复核明确指出「判合格时旧的记录事项不会被清空」，
     * 而那处代码确实没改）。把没过验收的改动合进用户配置的分支，等于把半成品
     * 当成成品留在主干上 —— 用户下次拉代码就踩坑。所以这里只落地、不合并。
     *
     * <p><b>但它必须可被发现、可一键取用</b>：修复前失败任务的改动既没合并、
     * 页面上也没有「改动文件」和 diff，用户唯一的选择是去命令行找那个
     * {@code task/wx-2-1796…} 分支 —— 而那个名字正是他不该被迫记住的东西。
     * 现在 diff 落库、分支名写进失败原因、详情页「现在合并」按钮对失败任务也开放。
     *
     * @return 合并状态（失败任务恒为 SKIPPED，note 说明改动在哪）
     */
    private MergeOutcome landFailedWork(HubTask task, String cwd, Capture capt) {
        if (capt == null || capt.commitSha() == null || capt.commitSha().isBlank()) {
            // 没有提交就没有可落地的东西。仍然记一条 SKIPPED，
            // 让页面那一栏不是空着让人猜"是没合并还是没跑"。
            return skip(task, "任务失败，没有可合并的提交");
        }
        String target = defaultBranchOf(task.getProjectId());
        String where = cwd == null || cwd.isBlank()
                ? "任务分支"
                : "task/" + Path.of(cwd).getFileName();
        return skip(task, "任务失败，改动保留在 " + where + " 上（提交 "
                + capt.commitSha().substring(0, Math.min(8, capt.commitSha().length()))
                + "），没有合并回 " + (target == null ? "默认分支" : target)
                + " —— 没过验收的改动不该进你的分支。确认可以用就点「现在合并」");
    }

    /**
     * 失败原因后面追加的一句"改动还在哪"，让微信那头也能看到成果没有凭空消失。
     *
     * <p>写成静态纯函数是为了能直接单测：这里一旦拼错，用户看到的就是
     * "任务失败了，但你改的东西在哪我不知道"，比不写更糟。
     *
     * @return 追加文本；没有值得说的改动时返回 null（不拿废话污染失败原因）
     */
    static String landedText(Capture capt, MergeOutcome merged) {
        if (capt == null || capt.commitSha() == null || capt.commitSha().isBlank()) {
            return null;
        }
        String sha = capt.commitSha().substring(0, Math.min(8, capt.commitSha().length()));
        String stat = capt.diffStat();
        StringBuilder sb = new StringBuilder();
        if (stat == null || stat.isBlank()) {
            // 没有改动量就别留「改动没有丢：，提交 …」这种断句，
            // 提交号本身就够用户找回东西了。
            sb.append("改动没有丢，提交 ").append(sha);
        } else {
            sb.append("改动没有丢：").append(stat);
            if (!stat.contains(sha)) {
                sb.append("，提交 ").append(sha);
            }
        }
        if (merged != null && merged.note() != null && !merged.note().isBlank()) {
            sb.append("。").append(merged.note());
        }
        return sb.toString();
    }

    /** 记一条"按配置/环境不合并"，返回给报告用。 */
    private MergeOutcome skip(HubTask task, String why) {
        try {
            taskMapper.setMergeResult(task.getId(), "SKIPPED", null, why, null);
        } catch (RuntimeException e) {
            log.debug("记录跳过合并失败：{}", e.getMessage());
        }
        taskService.log(task.getId(), TaskLog.TYPE_STATE, "未合并回默认分支：" + why);
        return new MergeOutcome("SKIPPED", why);
    }

    /** 合并结果，供执行报告引用。 */
    record MergeOutcome(String status, String note) {
    }

    /**
     * 手工再合一次（给接口用）。
     *
     * <p>为什么需要这个入口：自动合并默认是开的，但用户可能把它关掉（比如批量导入时
     * 不想让主副本频繁变动），而"目标分支上有别人的新提交、快进不了"又是需要人处理一下
     * 再重试的正常情况。没有这个入口，用户唯一的办法是去命令行手打 {@code git merge} ——
     * 而任务分支名（{@code task/web-1-1733…}）恰恰是他不该被迫去记的东西。
     *
     * <p>它<b>不受 {@code allowMergeMain} 约束</b>：那个开关管的是"别自动替我合并"，
     * 而这里是人自己点的，含义完全不同。其余判据（必须是托管 worktree、
     * 项目要填默认分支）照样生效。
     *
     * @return {@code {status, note, sha}}
     */
    public java.util.Map<String, Object> mergeNow(HubTask task) {
        if (task == null) {
            return java.util.Map.of("status", "FAILED", "note", "任务不存在");
        }
        // 成功和失败都允许人手工合并，但含义不同、理由不同：
        //   - 成功：自动合并可能被项目配置关掉了，或者目标分支上有别人的新提交快进不了；
        //   - 失败：改动恰恰是"没过验收的那份"。系统不会自动替你合（那等于把半成品
        //     留在主干上），但人看过 diff、认为可以接受时，必须有办法一键合进去 ——
        //     否则他唯一的出路是去命令行找 task/wx-2-1796… 这种他本不该记的分支名。
        // 正在跑/排队中的任务仍然拒绝：那时候改动还在动，合进去合的是个移动靶。
        String st = TaskStatus.normalize(task.getStatus());
        if (!com.aihub.task.entity.TaskStatus.SUCCESS.equals(st)
                && !com.aihub.task.entity.TaskStatus.FAILED.equals(st)) {
            return java.util.Map.of("status", "FAILED",
                    "note", "只有已结束的任务才能合并（当前状态："
                            + com.aihub.task.entity.TaskStatus.label(st) + "）");
        }
        MergeOutcome o = doMerge(task, task.getWorktreePath(), true);
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("status", o.status());
        m.put("note", o.note());
        HubTask fresh = taskMapper.selectById(task.getId());
        m.put("sha", fresh == null ? null : fresh.getMergeSha());
        return m;
    }

    /**
     * worktree 目录名（= 任务分支名去掉前缀）。
     *
     * <p>目录名是建它时的 slug（{@code web-1-1733…}、{@code wx-2-1796…}），
     * <b>不是</b> {@code TASK-10115}。用任务号去拼分支名会拼出一个不存在的分支 ——
     * 这与 {@code WorktreeRecycler.taskNoOf} 的取法必须是同一个。
     */
    private static String taskNoOfWorktree(HubTask task) {
        String p = task.getWorktreePath();
        if (p == null || p.isBlank()) {
            return "(未知)";
        }
        try {
            return Path.of(p).getFileName().toString();
        } catch (RuntimeException e) {
            return "(未知)";
        }
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    private static String safe(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null ? "" : b;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(已截断)";
    }

    @PreDestroy
    public void shutdown() {
        ThreadPoolExecutor pool = workers; // 可能从未创建过（一次都没派过任务）
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    /** 供接口查询"当前在跑几个任务"。 */
    public Map<String, Object> runtime() {
        ThreadPoolExecutor pool = workers;
        return Map.of("enabled", enabled, "inFlight", inFlight.size(),
                "maxWorkers", Math.max(1, maxWorkers),
                "poolSize", pool == null ? 0 : pool.getPoolSize(),
                "pollIntervalMs", pollIntervalMs, "stepTimeoutMs", stepTimeoutMs,
                "workflowEngines", workflowRegistry().all().stream()
                        .map(e -> Map.of("name", e.name(),
                                "displayName", e.displayName(),
                                "priority", e.priority()))
                        .toList());
    }
}
