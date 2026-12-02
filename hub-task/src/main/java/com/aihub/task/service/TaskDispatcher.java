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
import com.aihub.task.event.TaskOutcomeEvent;
import com.aihub.task.mapper.HubTaskMapper;
import com.aihub.task.mapper.TaskAgentMapper;
import com.aihub.task.mapper.TaskStepMapper;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    @Value("${hub.task.enabled:true}")
    private boolean enabled;

    @Value("${hub.task.poll-interval-ms:5000}")
    private long pollIntervalMs;

    @Value("${hub.task.step-timeout-ms:1800000}")
    private long stepTimeoutMs;

    /** 正在跑的任务 id，防止重复领取 */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "task-dispatch");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean polling = new AtomicBoolean(false);

    /**
     * 调度规则配置来源。可选：读不到就用配置文件里的 {@code hub.task.step-timeout-ms}。
     */
    private final org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
            settingReaderProvider;

    public TaskDispatcher(HubTaskMapper taskMapper, TaskStepMapper stepMapper,
                          TaskAgentMapper taskAgentMapper, AgentRegistryMapper agentMapper,
                          AgentRunMapper runMapper, AgentExecutionService executionService,
                          TaskService taskService, HubProjectMapper projectMapper,
                          ApplicationEventPublisher events,
                          org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
                                  settingReaderProvider) {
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
            HubTask next = taskMapper.selectNextQueued();
            if (next == null) {
                return;
            }
            if (!inFlight.add(next.getId())) {
                return;
            }
            workers.submit(() -> {
                try {
                    runTask(next);
                } catch (RuntimeException e) {
                    log.error("任务 {} 调度异常", next.getTaskNo(), e);
                    failTask(next, "调度异常：" + e.getMessage());
                } finally {
                    inFlight.remove(next.getId());
                }
            });
        } finally {
            polling.set(false);
        }
    }

    /**
     * 手动推进一个任务（不改队列，供接口/测试直接驱动）。
     * 已成功的任务不会被再次执行。
     */
    public void dispatchNow(HubTask task) {
        if (TaskStatus.terminal(task.getStatus())) {
            return;
        }
        if (!inFlight.add(task.getId())) {
            return;
        }
        workers.submit(() -> {
            try {
                runTask(taskMapper.selectById(task.getId()));
            } catch (RuntimeException e) {
                log.error("任务 {} 手动调度异常", task.getTaskNo(), e);
                failTask(task, "调度异常：" + e.getMessage());
            } finally {
                inFlight.remove(task.getId());
            }
        });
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
                task = taskMapper.selectById(task.getId());
                if (task == null || TaskStatus.CANCELLED.equals(task.getStatus())
                        || TaskStatus.PAUSED.equals(task.getStatus())) {
                    taskService.log(task.getId(), TaskLog.TYPE_STATE,
                            "任务在" + TaskStatus.label(task.getStatus()) + "状态下停止推进");
                    return;
                }
                TaskStep step = stepMapper.selectNextReady(task.getId());
                if (step == null) {
                    break; // 没有可执行的步骤了
                }
                lastRun = executeStep(task, step, agent, cwd);
                if (lastRun == null || !AgentRun.STATUS_SUCCESS.equals(lastRun.getStatus())) {
                    // 单步失败：不再继续后续步骤
                    markStepFailed(step, lastRun);
                    failTask(task, "步骤 " + step.getSeq() + " 执行失败："
                            + (lastRun == null
                            ? safe(lastStepError, "未取得执行结果")
                            : safe(lastRun.getError(), lastRun.getStopReason())));
                    return;
                }
            }

            // 所有步骤完成 → 验收
            taskService.transition(task, TaskStatus.VERIFYING);
            taskService.log(task.getId(), TaskLog.TYPE_STATE, "全部步骤完成，进入验收");
            BuildOutcome bo = verify(task, cwd);
            task.setBuildResult(bo.result());
            task.setTestResult(bo.testResult());
            task.setDiffStat(bo.diffStat());
            taskMapper.updateById(task);

            if ("FAILED".equals(bo.result())) {
                failTask(task, "编译验收未通过：" + bo.detail());
                return;
            }

            taskService.transition(task, TaskStatus.SUCCESS);
            task.setFinishedAt(java.time.LocalDateTime.now());
            task.setResultSummary(buildResultSummary(task, agent, lastRun, bo));
            taskMapper.updateById(task);
            // 重试成功的任务，库里那条上一轮的错误信息必须抹掉。
            // updateById 对 null 字段是忽略的（FieldStrategy.NOT_NULL），
            // 所以要在 updateById 之后再显式清一次，否则页面会出现
            // "成功"和"Hub 重启导致执行中断"同时显示的荒谬组合。
            taskMapper.clearError(task.getId());
            task.setErrorMessage(null);
            // 任务收尾了，参战记录也必须收尾。
            // 之前这里只更新了 hub_task，task_agent 里那条 PRIMARY 永远停在 RUNNING——
            // 页面上"执行 Agent"那一栏显示"执行中"，但任务已经成功了，自相矛盾。
            taskAgentMapper.selectByTask(task.getId()).forEach(ta -> {
                if (ta.getAgentId().equals(agent.getId())) {
                    taskAgentMapper.updateStatus(ta.getId(), TaskAgent.STATUS_DONE);
                }
            });
            taskService.log(task.getId(), TaskLog.TYPE_STATE, "任务成功：" + bo.summary());
            updateAgentStats(agent, true);
            publishOutcome(task, TaskStatus.SUCCESS, task.getResultSummary(), null, agent);

        } catch (RuntimeException e) {
            log.error("任务 {} 执行异常", task.getTaskNo(), e);
            failTask(task, "执行异常：" + e.getMessage());
        }
    }

    /**
     * 跑一个步骤：建会话（复用或新建）→ 发起 run → 等它到终态。
     *
     * <p>会话建不起来时不留"未取得执行结果"这种无信息量的错误——实测踩到过：
     * 目录非法时最终只显示"步骤 1 执行失败：未取得执行结果"，用户完全看不出
     * 是自己传错了路径。所以这里把异常原文带出去，由调用方写进 errorMessage。
     */
    private AgentRun executeStep(HubTask task, TaskStep step, AgentRegistry agent, String cwd) {
        stepMapper.updateStatus(step.getId(), TaskStep.RUNNING);
        step.setStatus(TaskStep.RUNNING);
        taskService.log(task.getId(), TaskLog.TYPE_STATE, "步骤 " + step.getSeq() + "/"
                + stepMapper.countByTask(task.getId()) + " 开始：" + step.getTitle());
        try {
            String sessionKey = "task-" + task.getId() + "-" + agent.getAgentKey();
            var session = executionService.createSession(agent.getAgentKey(), cwd,
                    "任务 " + task.getTaskNo() + " 步骤 " + step.getSeq());
            sessionKey = session.getSessionKey();
            taskAgentMapper.selectByTask(task.getId()).stream()
                    .filter(ta -> ta.getAgentId().equals(agent.getId()))
                    .findFirst()
                    .ifPresent(ta -> {
                        taskAgentMapper.updateSession(ta.getId(), session.getId());
                        taskAgentMapper.updateStatus(ta.getId(), TaskAgent.STATUS_RUNNING);
                    });
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, "已建立 ACP 会话 " + session.getAcpSessionId()
                    + "，模型 " + safe(session.getModel(), "默认"));

            AgentRun run = executionService.startRun(sessionKey, step.getDescription());
            lastStepError = null;
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, "已下发执行：" + run.getRunNo());
            AgentRun finished = awaitRun(run.getId(), stepTimeoutMs());
            step.setRunId(run.getId());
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
            } else if (finished != null) {
                lastStepError = "执行未成功（" + finished.getStatus() + "）："
                        + safe(finished.getError(), safe(finished.getStopReason(), "无更多信息"));
            }
            return finished;
        } catch (RuntimeException e) {
            lastStepError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            taskService.log(task.getId(), TaskLog.TYPE_AGENT, TaskLog.LEVEL_ERROR,
                    "步骤 " + step.getSeq() + " 无法执行：" + lastStepError);
            return null;
        }
    }

    /**
     * 最近一次步骤失败的具体原因。
     *
     * <p>用成员变量而不是返回值：{@code executeStep} 已经要返回 {@link AgentRun}，
     * 再包一层 record 会让调用处变啰嗦。派发是单线程串行跑一个任务的步骤
     * （{@code inFlight} 保证同一任务不会被并行领两次），所以这个字段不会被并发写乱。
     */
    private volatile String lastStepError;

    /** 轮询等 run 到终态。Agent 一次真实执行可能几分钟，所以给足超时。 */
    private AgentRun awaitRun(Long runId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            AgentRun r = runMapper.selectById(runId);
            if (r != null && (AgentRun.STATUS_SUCCESS.equals(r.getStatus())
                    || AgentRun.STATUS_FAILED.equals(r.getStatus())
                    || AgentRun.STATUS_CANCELLED.equals(r.getStatus())
                    || AgentRun.STATUS_TIMEOUT.equals(r.getStatus()))) {
                return r;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return runMapper.selectById(runId);
            }
        }
        return runMapper.selectById(runId);
    }

    /** 验收结果。 */
    private record BuildOutcome(String result, String testResult, String diffStat, String summary, String detail) {
    }

    /**
     * 验收：编译 + 测试 + Diff 统计。
     *
     * <p>绝不因为"Agent 说它编译过了"就跳过——需求原话是"Agent 完成任务后不能直接认定成功"。
     *
     * <p><b>找构建目录的顺序</b>（实测踩到）：先在项目配的 {@code build_command}
     * 能用的情况下直接用；否则自己找 pom.xml —— 但<b>不能只看根目录</b>。
     * 真实项目 {@code mgiot-pms} 是 {@code pms-server/} + {@code pms-web/} 的
     * 多模块仓，根目录压根没有 pom.xml，结果验收每次都记 SKIPPED：
     * 界面上显示"成功"，实际上一个字节都没编译过。这类"看起来验收了"比
     * 明确失败更危险，所以这里要么真的验，要么把"没验"说得清清楚楚。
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
        if (module != null) {
            dir = module;
        }

        List<String> buildCmd = configuredCommand(task, true);
        List<String> testCmd = configuredCommand(task, false);

        if (buildCmd == null) {
            if (module == null) {
                taskService.log(task.getId(), TaskLog.TYPE_BUILD, TaskLog.LEVEL_WARN,
                        "工作目录及一级子目录下都没有 pom.xml / package.json，且项目未配置构建命令。"
                                + "未执行编译 —— 结果记为 SKIPPED，不代表已验证");
                taskService.log(task.getId(), TaskLog.TYPE_BUILD, "改动统计：" + diff);
                return new BuildOutcome("SKIPPED", "SKIPPED", diff,
                        "未配置构建命令且未找到可编译的工程，未执行编译", "");
            }
            boolean maven = Files.exists(dir.resolve("pom.xml"));
            buildCmd = maven
                    ? List.of("mvn", "-q", "-DskipTests", "compile")
                    : List.of("npm", "run", "build");
            if (testCmd == null && maven) {
                testCmd = List.of("mvn", "-q", "test");
            }
        }
        taskService.log(task.getId(), TaskLog.TYPE_BUILD, "验收目录：" + dir);

        taskService.log(task.getId(), TaskLog.TYPE_BUILD, "执行 " + String.join(" ", buildCmd));
        CmdResult r = exec(dir, buildCmd, 600);
        if (r.exit != 0) {
            taskService.log(task.getId(), TaskLog.TYPE_BUILD, TaskLog.LEVEL_ERROR,
                    "编译失败(exit=" + r.exit + ")：\n" + truncate(r.output, 4000));
            return new BuildOutcome("FAILED", "SKIPPED", diff, "编译失败", truncate(r.output, 800));
        }
        taskService.log(task.getId(), TaskLog.TYPE_BUILD, "编译通过");

        if (testCmd == null) {
            taskService.log(task.getId(), TaskLog.TYPE_TEST, TaskLog.LEVEL_WARN,
                    "项目没有配置测试命令，跳过测试（记 SKIPPED）");
            return new BuildOutcome("SUCCESS", "SKIPPED", diff, "编译通过，未配置测试命令", "");
        }
        taskService.log(task.getId(), TaskLog.TYPE_TEST, "执行 " + String.join(" ", testCmd));
        CmdResult t = exec(dir, testCmd, 1200);
        if (t.exit != 0) {
            taskService.log(task.getId(), TaskLog.TYPE_TEST, TaskLog.LEVEL_ERROR,
                    "测试失败(exit=" + t.exit + ")：\n" + truncate(t.output, 4000));
            return new BuildOutcome("SUCCESS", "FAILED", diff, "编译通过，测试失败", truncate(t.output, 800));
        }
        taskService.log(task.getId(), TaskLog.TYPE_TEST, "测试通过");
        return new BuildOutcome("SUCCESS", "SUCCESS", diff, "编译与测试均通过", "");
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
        CmdResult r = exec(dir, List.of("bash", "-lc", "git status --porcelain | wc -l"), 30);
        if (r.exit != 0) {
            return "无法统计";
        }
        String n = r.output.trim();
        return "改动文件 " + n + " 个";
    }

    private void markStepFailed(TaskStep step, AgentRun run) {
        if (step == null) {
            return;
        }
        step.setStatus(TaskStep.FAILED);
        step.setErrorMessage(run == null
                ? safe(lastStepError, "未取得执行结果")
                : safe(run.getError(), run.getStopReason()));
        if (run != null) {
            step.setRunId(run.getId());
        }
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
                publishOutcome(fresh, TaskStatus.FAILED, null, reason, a);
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
            if (conversationId == null) {
                // 不是从渠道发起的任务（Web 端），没有"回报给谁"这回事
                return;
            }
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

    private String buildResultSummary(HubTask task, AgentRegistry agent, AgentRun lastRun, BuildOutcome bo) {
        StringBuilder sb = new StringBuilder();
        sb.append("任务 ").append(task.getTaskNo()).append(" 由 ").append(agent.getDisplayName())
                .append("（").append(agent.getAgentKey()).append("）执行完成。\n");
        sb.append("步数：").append(stepMapper.countByTask(task.getId()))
                .append("，成功 ").append(stepMapper.countSuccess(task.getId())).append("。\n");
        if (lastRun != null) {
            sb.append("改动：").append(nz(lastRun.getFilesChanged())).append(" 个文件（+")
                    .append(nz(lastRun.getAddedLines())).append("/-")
                    .append(nz(lastRun.getDeletedLines())).append("）。\n");
        }
        sb.append("编译：").append(bo.result()).append("；测试：").append(bo.testResult())
                .append("；").append(bo.diffStat()).append("。\n");
        if (lastRun != null && lastRun.getOutput() != null && !lastRun.getOutput().isBlank()) {
            sb.append("\nAgent 结论：").append(truncate(lastRun.getOutput().trim(), 1500));
        }
        return sb.toString();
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
        workers.shutdownNow();
    }

    /** 供接口查询"当前在跑几个任务"。 */
    public Map<String, Object> runtime() {
        return Map.of("enabled", enabled, "inFlight", inFlight.size(),
                "pollIntervalMs", pollIntervalMs, "stepTimeoutMs", stepTimeoutMs);
    }
}
