package com.aihub.agent.runtime;

import com.aihub.agent.acp.AcpClient;
import com.aihub.agent.entity.*;
import com.aihub.agent.mapper.*;
import com.aihub.agent.runtime.AgentProcessPool.Pooled;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.AuditSink;
import com.aihub.common.HubPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单 Agent 执行服务：建会话 → 发 prompt → 流式收结果 → 测改动 → 落库。
 *
 * <p>本阶段只做"一个 Agent 跑一次"，不做能力匹配与多 Agent 协作（属第四阶段）。
 *
 * <p><b>三条来自实测的硬约束</b>：
 * <ol>
 *   <li>ACP 的 cwd 不是安全边界，改动事实一律由 {@link WorkspaceGuard} 实测</li>
 *   <li>不能依赖 session/request_permission 拦截危险操作——实测 OpenCode 从不发这个请求</li>
 *   <li>session/new 成功不代表能干活，只有 prompt 真的返回才算成功</li>
 * </ol>
 */
@Service
public class AgentExecutionService {

    private static final Logger log = LoggerFactory.getLogger(AgentExecutionService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 允许 Agent 工作的根目录。任何 cwd 都必须落在这个前缀下，防止误把 Hub 自己或系统目录交出去。
     *
     * <p>从 {@link HubPaths} 解析而不是写死：写死的绝对路径会让校验逻辑只在某台机器上成立，
     * 一换用户（CI 的 runner 是 /home/runner）就连合法的临时目录都会被判越界。
     */
    private static String allowedRoot() {
        return HubPaths.homePath();
    }

    private final AgentProcessPool pool;
    private final AgentRegistryMapper registryMapper;
    private final AgentSessionMapper sessionMapper;
    private final AgentRunMapper runMapper;
    private final AgentRunLogMapper logMapper;
    private final RunEventBroadcaster broadcaster;

    /** ACP 权限请求的审批策略：路径越界即拒，危险命令即拒，工作区内编辑放行。 */
    private final PermissionPolicy permissionPolicy;

    /**
     * 审批裁决者（可选）。
     *
     * <p>没有实现时（例如单独跑 hub-agent 的测试）走纯 {@link PermissionPolicy}，
     * 危险命令一律拒绝 —— 缺省必须是拒绝而不是放行。
     * 有实现时（hub-server 里注入 ApprovalGate），危险命令会挂起等人工批准。
     *
     * <p>用 {@code ObjectProvider} 注入而不是构造器必填：审批模块是上层，
     * 让下层强依赖上层会形成循环依赖（hub-approval → hub-agent → hub-approval）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private org.springframework.beans.factory.ObjectProvider<PermissionApprover> approverProvider;

    /**
     * 审计埋点。没有实现时（单独跑 hub-agent 测试）用 {@code AuditSink.NONE} 兜底 ——
     * 审计缺失可接受，执行链路因注入失败而挂掉不可接受。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.aihub.common.AuditSink> auditSinkProvider;

    private com.aihub.common.AuditSink auditSink() {
        if (auditSinkProvider == null) {
            return com.aihub.common.AuditSink.NONE;
        }
        com.aihub.common.AuditSink s = auditSinkProvider.getIfAvailable();
        return s == null ? com.aihub.common.AuditSink.NONE : s;
    }

    /**
     * 本次执行的超时毫秒数。
     *
     * <p>每次执行现读设置：这是一个兜底闸门，用户在配置页把它从 30 分钟调到 5 分钟，
     * 期望是下一个执行就按新值掐。缓存到字段就得重启，而重启会中断正在跑的任务 ——
     * 想收紧超时的人恰恰最需要"立刻生效"。
     */
    private long runTimeout() {
        if (settingReaderProvider != null) {
            com.aihub.common.SettingReader r = settingReaderProvider.getIfAvailable();
            if (r != null) {
                int minutes = r.intValue(com.aihub.common.SettingKeys.AGENT_RUN_TIMEOUT_MINUTES, 0);
                if (minutes > 0) {
                    return minutes * 60_000L;
                }
            }
        }
        return runTimeoutMs > 0 ? runTimeoutMs : 1_800_000L;
    }

    /** 单次执行超时。超过即发 session/cancel，仍不返回则判 TIMEOUT。 */
    @Value("${hub.agent.run-timeout-ms:1800000}")
    private long runTimeoutMs;

    /**
     * 系统配置里的硬超时覆盖（分钟）。
     *
     * <p>可空：单测直接 new 时不注入；没有实现时退回 {@link #runTimeoutMs}。
     * 用 {@code ObjectProvider} 而不是构造器必填，理由同 {@link #approverProvider} ——
     * hub-agent 是被上层依赖的模块，不该反向要求 hub-system 一定在场。
     */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.aihub.common.SettingReader>
            settingReaderProvider;

    /** 正在跑的 run：runId -> 取消标记（用于取消时先发 cancel 再等 Agent 收尾）。 */
    private final Map<Long, RunContext> active = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent-run");
        t.setDaemon(true);
        return t;
    });

    /**
     * 对外编号：RUN-10000 + 主键。
     *
     * <p>用主键而非计数器，是因为计数器活在内存里，Hub 一重启就归零，
     * 而库里的历史记录还在，必然撞唯一键。主键由数据库发放，跨重启单调。
     */
    private static String formatRunNo(Long id) {
        return "RUN-" + (10000 + id);
    }

    public AgentExecutionService(AgentProcessPool pool,
                                 AgentRegistryMapper registryMapper,
                                 AgentSessionMapper sessionMapper,
                                 AgentRunMapper runMapper,
                                 AgentRunLogMapper logMapper,
                                 RunEventBroadcaster broadcaster,
                                 PermissionPolicy permissionPolicy) {
        this.pool = pool;
        this.registryMapper = registryMapper;
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.logMapper = logMapper;
        this.broadcaster = broadcaster;
        this.permissionPolicy = permissionPolicy;
    }

    /**
     * 占用投影。
     *
     * <p>用字段注入而不是构造器参数：{@code hub-agent} 是被上层依赖的模块，
     * 加构造器参数会让所有调用方跟着改；而且这里缺了它业务照样能跑
     * （只是仪表盘上的占用数字不动），不该因为一个展示组件而起不来。
     */
    @Autowired(required = false)
    private com.aihub.agent.service.AgentOccupancy occupancy;

    /**
     * Hub 重启后收拾上一轮留下的残局。
     *
     * <p>两件事都必须做，缺一件就会出「状态卡在 RUNNING」的假象：
     * <ol>
     *   <li>RUNNING/QUEUED 的 run 标 FAILED —— 子进程已死，没有任何东西能再推进它们；</li>
     *   <li>还开着的 agent_session 全部 CLOSED —— ACP 会话活在子进程内存里，进程没了会话就没了。
     *       实测不关的话，下次执行复用旧 acpSessionId 会被 Agent 回
     *       {@code Invalid params: session not found: ses_xxx}，run 一路卡到超时才失败。</li>
     * </ol>
     */
    @jakarta.annotation.PostConstruct
    public void recoverOrphans() {
        try {
            int n = runMapper.markOrphansFailed();
            if (n > 0) {
                log.warn("启动时清理了 {} 条上次残留的未完成执行记录", n);
            }
        } catch (RuntimeException e) {
            log.warn("清理残留执行记录失败: {}", e.getMessage());
        }
        try {
            int n = sessionMapper.closeAllOpenOnStartup();
            if (n > 0) {
                log.warn("启动时作废了 {} 个已失效的 ACP 会话（子进程随上次退出而消失）", n);
            }
        } catch (RuntimeException e) {
            log.warn("清理失效会话失败: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        active.values().forEach(ctx -> ctx.cancelled.set(true));
        pool.evictAll();
        executor.shutdownNow();
    }

    // ------------------------------------------------------------ 会话

    /** 新建会话。cwd 必须是 ALLOWED_ROOT 下的真实目录。 */
    public AgentSession createSession(String agentKey, String cwd, String title) {
        String normalized = normalizeCwd(cwd);
        AgentRegistry agent = registryMapper.selectByKey(agentKey);
        if (agent == null) {
            throw new BusinessException(ErrorCode.AGENT_NOT_FOUND);
        }
        if (!AgentStatus.ONLINE.equals(agent.getStatus()) && !AgentStatus.BUSY.equals(agent.getStatus())) {
            throw new BusinessException(ErrorCode.AGENT_OFFLINE,
                    "Agent 当前状态为「" + AgentStatus.label(agent.getStatus()) + "」，不能接受任务");
        }
        // 并发上限按"正在执行的会话数"判，不按"打开过的会话数"判。
        // 实测踩过：在 A 目录留下一条闲置会话后，去 B 目录执行直接报
        // 「已达最大并发 1，请先关闭旧会话」——而那时没有任何任务在跑。
        if (sessionMapper.countBusyByAgent(agent.getId()) >= safeMax(agent.getMaxConcurrency())) {
            throw new BusinessException(ErrorCode.AGENT_BUSY,
                    "已达最大并发 " + safeMax(agent.getMaxConcurrency()) + "，有任务正在执行，请等它结束或先取消");
        }

        Pooled pooled = pool.acquire(agentKey);
        // 建会话阶段还没有 run，ctx 传 null：策略判定照常，只是不写执行日志。
        installRequestHandler(pooled, normalisedRoot(normalized), null);

        ObjectNode params = MAPPER.createObjectNode();
        params.put("cwd", normalized);
        params.set("mcpServers", MAPPER.createArrayNode());
        JsonNode result;
        try {
            result = pooled.client().request("session/new", params, 60_000);
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.AGENT_ERROR, "建立会话失败: " + e.getMessage());
        }
        String acpSessionId = result.path("sessionId").asText(null);
        if (acpSessionId == null) {
            throw new BusinessException(ErrorCode.AGENT_ERROR, "Agent 未返回 sessionId");
        }

        AgentSession session = new AgentSession();
        session.setSessionKey(UUID.randomUUID().toString().replace("-", ""));
        session.setAgentId(agent.getId());
        session.setAgentKey(agentKey);
        session.setAcpSessionId(acpSessionId);
        session.setProtocolVersion(1);
        session.setModel(pickConfigValue(result.path("configOptions"), "model"));
        session.setMode(pickConfigValue(result.path("configOptions"), "mode"));
        session.setCwd(normalized);
        session.setStatus(AgentSession.STATUS_ACTIVE);
        session.setRunCount(0);
        session.setTitle(title == null || title.isBlank() ? "手动会话" : title.trim());
        session.setCreatedAt(LocalDateTime.now());
        session.setLastActiveAt(LocalDateTime.now());
        sessionMapper.insert(session);

        log.info("会话已建立: sessionKey={} agent={} acp={} cwd={}",
                session.getSessionKey(), agentKey, acpSessionId, normalized);
        return session;
    }

    /** 关闭会话：解除事件订阅并通知 Agent 释放。 */
    public void closeSession(String sessionKey) {
        AgentSession session = sessionMapper.selectByKey(sessionKey);
        if (session == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        closeSession(session);
    }

    /**
     * 按数据库 id 关闭会话。任务收尾时手上只有 {@code hub_task_agent.session_id}，
     * 没有 sessionKey —— 这条路径就是为它准备的。
     *
     * <p>找不到就当已关：收尾是"尽力而为"的动作，不该因为一行记录不在了而抛异常，
     * 把整个任务收尾流程带崩。
     */
    public boolean closeSessionById(Long sessionId) {
        if (sessionId == null) {
            return false;
        }
        AgentSession session = sessionMapper.selectById(sessionId);
        if (session == null) {
            return false;
        }
        return closeSession(session);
    }

    /**
     * 真正的关闭逻辑。返回是否真的从打开态转成了关闭态。
     *
     * <p><b>幂等</b>：已经 CLOSED 的直接返回 false。回收器和任务收尾可能同时碰到
     * 同一条会话，两边都发一次 session/close 会让 Agent 报 "session not found"。
     */
    private boolean closeSession(AgentSession session) {
        if (AgentSession.STATUS_CLOSED.equals(session.getStatus())) {
            return false;
        }
        pool.unsubscribe(session.getAcpSessionId());
        // 只在进程还活着的时候发 session/close。
        //
        // 这里原先是 pool.acquire(...)，而 acquire 的语义是"没有就拉一个" —— 于是一个
        // 进程早就退出的会话，关闭动作会先凭空拉起一个全新的 Agent 子进程，再对它发
        // "关闭一个它从没见过的 sessionId"。回收器接进来之后这条路径会每分钟走一遍，
        // 等于用回收动作不断制造新进程，与回收的目的正好相反。
        if (session.getAcpSessionId() != null && pool.isRunning(session.getAgentKey())) {
            try {
                ObjectNode params = MAPPER.createObjectNode();
                params.put("sessionId", session.getAcpSessionId());
                pool.acquire(session.getAgentKey()).client().request("session/close", params, 10_000);
            } catch (RuntimeException e) {
                // 部分 Agent 不支持 session/close，属正常，不当失败处理
                log.debug("session/close 不受支持或被忽略: {}", e.getMessage());
            }
        }
        sessionMapper.closeSession(session.getId(), AgentSession.STATUS_CLOSED);
        session.setStatus(AgentSession.STATUS_CLOSED);
        // 关掉会话也可能把最后一个占用的槽位释放掉
        markBusy(session.getAgentId());
        log.info("会话已关闭: id={} agent={} cwd={} runCount={}",
                session.getId(), session.getAgentKey(), session.getCwd(), session.getRunCount());
        return true;
    }

    // ------------------------------------------------------------ 执行

    /**
     * 发起一次执行。立刻返回 runNo，真正的执行在后台线程里跑。
     *
     * <p>返回而非阻塞的理由：一次 Agent 执行可能几分钟到几十分钟，
     * 让 HTTP 请求挂着既违反"不得无限阻塞"，也没法让前端看进度。
     */
    public AgentRun startRun(String sessionKey, String prompt) {
        return startRun(sessionKey, prompt, null, null);
    }

    /**
     * 发起一次执行，并声明它属于哪个任务。
     *
     * <p>任务身份一路传到 {@link PermissionApprover}，审批单上才有"是哪个任务在等"。
     * 原来这里没有这个参数，审批中心只能显示一条孤零零的命令原文。
     */
    public AgentRun startRun(String sessionKey, String prompt, Long taskId, String taskNo) {
        AgentSession session = sessionMapper.selectByKey(sessionKey);
        if (session == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        if (!session.canAcceptRun()) {
            throw new BusinessException(ErrorCode.AGENT_BUSY, "该会话正在执行中，请等待或先取消");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "指令不能为空");
        }

        AgentRun run = new AgentRun();
        // 先用临时号占位再过一次 UPDATE 换成正式号。
        // 不能直接用内存计数器：重启即归零，实测会撞 uk_agent_run_no（Duplicate entry 'RUN-10001'）。
        // 临时号必须塞进 VARCHAR(32)：完整 UUID 是 40 字符，实测报 Data too long for column 'run_no'。
        run.setRunNo("TMP-" + UUID.randomUUID().toString().substring(0, 24));
        run.setSessionId(session.getId());
        run.setAgentId(session.getAgentId());
        run.setAgentKey(session.getAgentKey());
        run.setPrompt(prompt);
        run.setStatus(AgentRun.STATUS_RUNNING);
        run.setStartedAt(LocalDateTime.now());
        run.setCreatedAt(LocalDateTime.now());
        runMapper.insert(run);

        // 编号由自增主键推导，数据库层面天然唯一：重启、并发、多实例都不会重号。
        String runNo = formatRunNo(run.getId());
        runMapper.updateRunNo(run.getId(), runNo);
        run.setRunNo(runNo);

        sessionMapper.bumpRunCount(session.getId());
        sessionMapper.updateStatus(session.getId(), AgentSession.STATUS_BUSY, null);
        // 立刻把"占用"写回注册表，不等定时巡检。
        //
        // 巡检是两分钟一轮的兜底，而这里才是事实发生的时刻。只靠巡检的话，
        // 一个刚开跑的任务在最长两分钟内仍然显示"在线空闲"，调度器会照旧
        // 把第二张活派给同一个 Agent，撞出一句「已达最大并发」。
        // 失败不影响执行：状态展示是次要的，跑任务才是主要的。
        markBusy(session.getAgentId());

        RunContext ctx = new RunContext(run, session, normalisedRoot(session.getCwd()));
        ctx.bindTask(taskId, taskNo);
        active.put(run.getId(), ctx);
        executor.submit(() -> execute(ctx));
        return run;
    }

    /**
     * 把"这个 Agent 现在有几个活在跑"同步回注册表。
     *
     * <p>具体判定在 {@link com.aihub.agent.service.AgentOccupancy} —— 定时巡检也用它，
     * 两条路必须同一套规则，否则"及时"和"兜底"会互相打架、状态来回抖。
     * 这里只是转一手，并吞掉异常：状态展示是次要的，跑任务才是主要的。
     */
    private void markBusy(Long agentId) {
        if (occupancy != null) {
            occupancy.sync(agentId);
        }
    }

    /**
     * 这一轮执行是不是被审批挂起了？
     *
     * @return 挂起时的审批单号；没挂起（或记录已被清理）返回 {@code null}
     *
     * <p>查的是库而不是内存里的 RunContext：Agent 拿到 cancelled 后几秒就收尾，
     * 上下文已经出表，而调度器两秒轮询一次，很可能正好错过那几秒。
     * 落库的单号不会错过，这也是它能被信任的原因。
     */
    public String pendingApprovalOf(Long runId) {
        if (runId == null) {
            return null;
        }
        RunContext ctx = active.get(runId);
        if (ctx != null && ctx.pendingApprovalNo != null) {
            return ctx.pendingApprovalNo;
        }
        try {
            String no = runMapper.selectPendingApproval(runId);
            return no == null || no.isBlank() ? null : no;
        } catch (RuntimeException e) {
            log.debug("查 run {} 的挂起审批单失败：{}", runId, e.getMessage());
            return null;
        }
    }

    /** 取消执行：发 session/cancel，等 Agent 自己收尾（比强杀进程干净，能拿到部分结果）。 */
    public void cancel(Long runId) {
        RunContext ctx = active.get(runId);
        if (ctx == null) {
            AgentRun run = runMapper.selectById(runId);
            if (run == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "执行记录不存在");
            }
            throw new BusinessException(ErrorCode.TASK_STATE_INVALID, "该执行已结束，无法取消");
        }
        ctx.cancelled.set(true);
        ctx.log(AgentRunLog.KIND_LIFECYCLE, "用户请求取消执行，已向 Agent 发送 session/cancel");
        try {
            ObjectNode params = MAPPER.createObjectNode();
            params.put("sessionId", ctx.session.getAcpSessionId());
            ctx.client.notify("session/cancel", params);
        } catch (RuntimeException e) {
            ctx.log(AgentRunLog.KIND_ERROR, "发送取消失败: " + e.getMessage());
        }
    }

    /**
     * 某个任务此刻还在跑的执行，返回 runId。
     *
     * <p>为什么要从内存里找：{@code agent_run} 表没有 {@code task_id} 列，
     * 而"任务与执行"的关系是在 {@link #startRun} 里回填到 {@link RunContext} 的。
     * 走数据库只能拿 session 反查（hub_task_agent.session_id → agent_session →
     * agent_run.session_id AND status='RUNNING'），既绕又会在刚落库那一瞬漏掉。
     *
     * <p>只返回还没被取消过的：已经在取消路上的不必再发一次 session/cancel，
     * 重复发只是多打两条日志。
     */
    public List<Long> runningRunIdsOf(Long taskId) {
        if (taskId == null) {
            return List.of();
        }
        List<Long> out = new java.util.ArrayList<>();
        for (Map.Entry<Long, RunContext> e : active.entrySet()) {
            RunContext ctx = e.getValue();
            if (ctx == null || ctx.cancelled.get()) {
                continue;
            }
            if (taskId.equals(ctx.taskId)) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    private void execute(RunContext ctx) {
        AgentRun run = ctx.run;
        AgentSession session = ctx.session;
        long startedAt = System.currentTimeMillis();
        WorkspaceGuard.Baseline baseline = null;
        StringBuilder output = new StringBuilder();
        AtomicInteger chunkCount = new AtomicInteger();

        try {
            Pooled pooled = pool.acquire(session.getAgentKey());
            ctx.client = pooled.client();
            // 重新安装一次：建会话时 ctx 为 null（那时还没有 run，权限日志无处可写），
            // 到执行阶段换成带 ctx 的版本，审批记录才能落到这次 run 的日志里。
            installRequestHandler(pooled, normalisedRoot(normalizeCwd(session.getCwd())), ctx);
            ctx.log(AgentRunLog.KIND_LIFECYCLE,
                    "开始执行 " + run.getRunNo() + "，Agent=" + session.getAgentKey()
                            + "，会话=" + session.getAcpSessionId() + "，工作目录=" + session.getCwd());

            // 订阅该会话的事件
            pool.subscribe(session.getAcpSessionId(), (sid, update) -> {
                try {
                    handleUpdate(ctx, update, output, chunkCount);
                } catch (RuntimeException e) {
                    log.warn("处理 session/update 失败: {}", e.getMessage());
                }
            });

            baseline = WorkspaceGuard.capture(session.getCwd());

            if (ctx.cancelled.get()) {
                throw new CancelledException();
            }

            ObjectNode params = MAPPER.createObjectNode();
            params.put("sessionId", session.getAcpSessionId());
            ArrayNode promptArr = params.putArray("prompt");
            ObjectNode textPart = promptArr.addObject();
            textPart.put("type", "text");
            textPart.put("text", run.getPrompt());

            JsonNode result = ctx.client.request("session/prompt", params, runTimeout());
            flushMessageBuffer(ctx, output, chunkCount);

            String stopReason = result.path("stopReason").asText("end_turn");
            run.setStopReason(stopReason);
            applyUsage(run, result.path("usage"));

            boolean cancelled = ctx.cancelled.get() || "cancelled".equalsIgnoreCase(stopReason);
            run.setStatus(cancelled ? AgentRun.STATUS_CANCELLED : AgentRun.STATUS_SUCCESS);
            if (!cancelled) {
                ctx.log(AgentRunLog.KIND_LIFECYCLE, "执行结束，stopReason=" + stopReason);
            }

        } catch (CancelledException e) {
            run.setStatus(AgentRun.STATUS_CANCELLED);
            ctx.log(AgentRunLog.KIND_LIFECYCLE, "执行已被取消");
        } catch (AcpClient.AcpException e) {
            boolean timeout = e.getMessage() != null && e.getMessage().contains("超时");
            run.setStatus(timeout ? AgentRun.STATUS_TIMEOUT : AgentRun.STATUS_FAILED);
            run.setError(truncate(e.getMessage(), 4000));
            ctx.log(AgentRunLog.KIND_ERROR, (timeout ? "执行超时：" : "执行失败：") + e.getMessage());
        } catch (RuntimeException e) {
            run.setStatus(AgentRun.STATUS_FAILED);
            run.setError(truncate(String.valueOf(e.getMessage()), 4000));
            ctx.log(AgentRunLog.KIND_ERROR, "执行异常: " + e.getMessage());
            log.error("执行 {} 异常", run.getRunNo(), e);
        } finally {
            pool.unsubscribe(session.getAcpSessionId());
            flushMessageBuffer(ctx, output, chunkCount);

            // 无论成败都测改动：失败也可能改了文件，这些信息比"失败"三个字有用得多
            if (baseline != null) {
                try {
                    WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);
                    run.setFilesChanged(report.files.size());
                    run.setAddedLines(report.totalAdded());
                    run.setDeletedLines(report.totalDeleted());
                    if (!report.outOfBound.isEmpty()) {
                        run.setOutOfBoundFiles(String.join("\n", report.outOfBound));
                        ctx.log(AgentRunLog.KIND_FS, "⚠ 检测到越界改动（工作目录之外）：\n"
                                + String.join("\n", report.outOfBound));
                    }
                    ctx.log(AgentRunLog.KIND_FS, "改动文件 " + report.files.size()
                            + " 个，+" + report.totalAdded() + " / -" + report.totalDeleted()
                            + (report.files.isEmpty() ? "" : "\n" + String.join("\n", report.files)));
                } catch (RuntimeException e) {
                    log.warn("改动检测失败: {}", e.getMessage());
                }
            }

            String finalText = output.toString().trim();
            run.setOutput(truncate(finalText, 200_000));
            run.setFinishedAt(LocalDateTime.now());
            run.setDurationMs(System.currentTimeMillis() - startedAt);
            run.setUpdatedAt(LocalDateTime.now());
            if (run.getStatus() == null) {
                run.setStatus(AgentRun.STATUS_FAILED);
            }
            try {
                runMapper.finish(run);
            } catch (RuntimeException e) {
                log.error("写入执行结果失败 runNo={}", run.getRunNo(), e);
            }
            // 用 updateStatusTouch：顺手把 last_active_at 推到此刻。
            // 会话不在这里关（ACTIVE 的会话允许复用跑下一轮，比如"即时执行"），
            // 但"最后一轮何时结束"必须如实记下来 —— 闲置回收器全靠这个时刻判断。
            // 若沿用 updateStatus，last_active_at 会停在 run 开始那一刻，
            // 一个跑了半小时的会话收尾时就显得"闲了半小时"，刚干完活就被回收。
            sessionMapper.updateStatusTouch(session.getId(), AgentSession.STATUS_ACTIVE, run.getError());
            active.remove(run.getId());
            // 这一轮结束了，占用要立刻降回来。
            // 停在 BUSY 是最坏的"卡住"：进程好好的、页面显示忙碌、调度器再也不派活。
            markBusy(session.getAgentId());

            ctx.log(AgentRunLog.KIND_LIFECYCLE, "执行记录已归档，耗时 "
                    + (run.getDurationMs() / 1000.0) + " 秒");
            broadcaster.complete(run.getId());
        }
    }

    /** 处理一条 session/update。这是流式输出的核心。 */
    private void handleUpdate(RunContext ctx, JsonNode update, StringBuilder output, AtomicInteger chunks) {
        String kind = update.path("sessionUpdate").asText("");
        switch (kind) {
            case "agent_message_chunk" -> {
                String text = update.path("content").path("text").asText("");
                if (!text.isEmpty()) {
                    // Codex 会把 CLI 的 stderr 告警当成消息内容推过来，混进正文里
                    // （实测：output 变成 "Model metadata for ... not found. ...PONG"）。
                    // 只过滤开头一段，正常内容零延迟透传；被滤掉的内容以后以 NOTICE 单独留痕。
                    String clean = ctx.noise.filter(text);
                    if (!clean.isEmpty()) {
                        output.append(clean);
                        chunks.incrementAndGet();
                        // 流式推给前端；落库走批量，避免每个 token 写一次数据库
                        ctx.publish(RunEvent.of(0, "MESSAGE", clean));
                    }
                }
            }
            case "agent_thought_chunk" -> {
                String text = update.path("content").path("text").asText("");
                if (!text.isEmpty()) {
                    ctx.publish(RunEvent.of(0, "THOUGHT", text));
                }
            }
            case "tool_call", "tool_call_update" -> {
                String title = update.path("title").asText("");
                String status = update.path("status").asText("");
                String toolKind = update.path("kind").asText("");
                String path = "";
                JsonNode locs = update.path("locations");
                if (locs.isArray() && !locs.isEmpty()) {
                    path = locs.get(0).path("path").asText("");
                }
                String summary = "[" + status + "] " + toolKind + " " + title
                        + (path.isEmpty() ? "" : " → " + path);
                // 只有 pending / completed 才落库，in_progress 太碎
                if (!"in_progress".equals(status)) {
                    ctx.log(AgentRunLog.KIND_TOOL, summary);
                }
                ctx.publish(RunEvent.of(0, "TOOL", summary));
            }
            case "usage_update" -> {
                long used = update.path("used").asLong(0);
                long size = update.path("size").asLong(0);
                ctx.publish(RunEvent.of(0, "USAGE", "上下文 " + used + " / " + size + " tokens"));
            }
            case "available_commands_update" -> {
                // Agent 启动时推的命令清单，对执行无意义，只记一条避免日志噪音
                ctx.log(AgentRunLog.KIND_LIFECYCLE, "Agent 支持 "
                        + update.path("availableCommands").size() + " 个快捷指令");
            }
            default -> {
                // 未知 update 类型：记录但不报错，保证向后兼容新版本 Agent
                log.debug("未处理的 session/update 类型: {}", kind);
            }
        }
    }

    // ------------------------------------------------------- 反向请求处理

    /**
     * 安装反向请求处理器。
     *
     * <p>实测 OpenCode 不发权限请求、用自己的工具读写文件，所以这里的 fs 拦截对它不生效。
     * 仍然实现，是因为其它 Agent（Claude/Codex 的 ACP 适配器）可能真的把文件操作委托给客户端，
     * 那种情况下这里是唯一的事前防线。
     *
     * @param ctx 执行上下文，仅用于写权限日志；建会话阶段还没有 run，允许为 null
     */
    private void installRequestHandler(Pooled pooled, String root, RunContext ctx) {
        pooled.client().onRequest((req, id) -> {
            String method = req.path("method").asText("");
            JsonNode params = req.path("params");
            try {
                switch (method) {
                    case "fs/read_text_file" -> {
                        String path = params.path("path").asText("");
                        if (!within(root, path)) {
                            pooled.client().replyError(id, -32000, "拒绝访问工作目录之外的路径: " + path);
                            return;
                        }
                        String content = Files.readString(Path.of(path), StandardCharsets.UTF_8);
                        ObjectNode result = MAPPER.createObjectNode();
                        result.put("content", content);
                        pooled.client().reply(id, result);
                    }
                    case "fs/write_text_file" -> {
                        String path = params.path("path").asText("");
                        if (!within(root, path)) {
                            pooled.client().replyError(id, -32000, "拒绝写入工作目录之外的路径: " + path);
                            return;
                        }
                        Files.createDirectories(Path.of(path).getParent());
                        Files.writeString(Path.of(path), params.path("content").asText(""), StandardCharsets.UTF_8);
                        pooled.client().reply(id, MAPPER.createObjectNode());
                    }
                    case "session/request_permission" -> {
                        // 实测：Codex 改文件前必定先问；一律回 cancelled 会让它"想改但没人批"，
                        // 任务表面成功、实际零改动。
                        //
                        // 两级裁决：
                        //   有 ApprovalGate 时 → 危险命令建审批单并挂起（等人在后台点同意）；
                        //   没有时（单测/独立运行）→ 退回 PermissionPolicy，危险命令一律拒绝。
                        PermissionApprover approver = approverProvider == null
                                ? null : approverProvider.getIfAvailable();
                        boolean allowed;
                        String reason;
                        String pendingRef = null;

                        if (approver != null) {
                            var v = approver.decide(params, root,
                                    ctx == null || ctx.run == null ? null : ctx.run.getId(),
                                    ctx == null || ctx.session == null ? null : ctx.session.getAgentKey(),
                                    ctx == null ? null : ctx.taskId,
                                    ctx == null ? null : ctx.taskNo);
                            allowed = v.allowed();
                            reason = v.reason();
                            pendingRef = v.pending();
                            // 挂起单号先落库再回话。
                            // 顺序很重要：Agent 拿到 cancelled 后几秒内就收尾，
                            // run 进终态、上下文出表；调度器两秒轮询一次，
                            // 全靠内存标记会有窗口漏掉，表现是"在等审批"被误判成"没跑成"。
                            if (pendingRef != null && ctx != null && ctx.run != null) {
                                ctx.pendingApprovalNo = pendingRef;
                                try {
                                    runMapper.setPendingApproval(ctx.run.getId(), pendingRef);
                                } catch (RuntimeException e) {
                                    log.warn("记录 run {} 的挂起审批单失败：{}", ctx.run.getId(), e.getMessage());
                                }
                            }
                        } else {
                            PermissionPolicy.Decision d = permissionPolicy.decide(params, root);
                            permissionPolicy.auditLog(root, "request_permission", d);
                            allowed = d.allowed();
                            reason = d.reason();
                        }
                        // 被拒绝的动作必须进审计：事后要能回答"Agent 想干什么、谁拦的、为什么"。
                        // 等待审批的不记 DENIED —— 那还没被否决，只是挂起。
                        if (!allowed && pendingRef == null) {
                            try {
                                String pv = params.toString();
                                auditSink().denied(AuditSink.ACTION_EXECUTE, AuditSink.TARGET_RUNTIME,
                                        ctx == null || ctx.run == null ? null
                                                : "run-" + ctx.run.getId(),
                                        "Agent 权限请求被拒绝："
                                                + (ctx == null || ctx.session == null ? "" : ctx.session.getAgentKey()),
                                        reason + "；请求内容：" + (pv.length() > 500
                                                ? pv.substring(0, 500) + "…" : pv));
                            } catch (RuntimeException e) {
                                log.debug("写权限拒绝审计失败，忽略", e);
                            }
                        }

                        ObjectNode result = MAPPER.createObjectNode();
                        JsonNode options = params.path("options");
                        String optionId = permissionPolicy.pickOptionId(options, allowed);
                        if (allowed && optionId != null) {
                            result.putObject("outcome")
                                    .put("outcome", "selected")
                                    .put("optionId", optionId);
                            if (ctx != null) {
                                ctx.log(AgentRunLog.KIND_PERMISSION,
                                        "已批准：" + reason + "（optionId=" + optionId + "）");
                            }
                        } else {
                            result.putObject("outcome").put("outcome", "cancelled");
                            if (ctx != null) {
                                // 挂起等审批与"被拒绝"是两件事，日志里必须区分 ——
                                // 都写"已拒绝"的话，人会以为操作被系统否了，
                                // 而不是"还在等他点同意"。
                                String prefix = pendingRef != null ? "等待审批（" + pendingRef + "）：" : "已拒绝：";
                                ctx.log(AgentRunLog.KIND_PERMISSION, prefix + reason);
                            }
                        }
                        pooled.client().reply(id, result);
                    }
                    default -> {
                        // 其余反向请求（工具调用代理等）不回放行，明确拒绝并留痕。
                        ObjectNode result = MAPPER.createObjectNode();
                        result.putObject("outcome").put("outcome", "cancelled");
                        pooled.client().reply(id, result);
                        if (ctx != null) {
                            ctx.log(AgentRunLog.KIND_PERMISSION, "未实现的客户端请求已被拒绝: " + method);
                        }
                    }
                }
            } catch (IOException e) {
                pooled.client().replyError(id, -32603, "文件操作失败: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------- 工具

    private void flushMessageBuffer(RunContext ctx, StringBuilder output, AtomicInteger chunks) {
        // 把过滤器里还没吐出的残余取出。
        // 必须做：短答复（如 "PONG"）没有换行，会一直留在开头的缓冲里，
        // 不取出来就会变成"任务成功但没有输出"。
        String rest = ctx.noise.finish();
        if (!rest.isEmpty()) {
            output.append(rest);
            chunks.incrementAndGet();
        }
        // 被剥离的告警单独留一条 NOTICE：正文要干净，排障信息也不能丢
        String noticed = ctx.noise.noticedText();
        if (!noticed.isEmpty()) {
            ctx.log(AgentRunLog.KIND_NOTICE, "Agent 启动提示（已从正文剥离）：\n" + noticed);
        }
        // 消息内容已经整体在 output 里，这里只在结束时补一条汇总日志，
        // 保证"刷新页面后能从数据库还原出 Agent 说了什么"
        if (chunks.get() > 0) {
            ctx.log(AgentRunLog.KIND_MESSAGE, truncate(output.toString(), 100_000));
            chunks.set(0);
        }
    }

    private void applyUsage(AgentRun run, JsonNode usage) {
        if (usage == null || usage.isMissingNode()) {
            return;
        }
        run.setInputTokens(usage.path("inputTokens").isNumber() ? usage.path("inputTokens").asInt() : null);
        run.setOutputTokens(usage.path("outputTokens").isNumber() ? usage.path("outputTokens").asInt() : null);
        run.setTotalTokens(usage.path("totalTokens").isNumber() ? usage.path("totalTokens").asInt() : null);
    }

    public static String normalizeCwd(String cwd) {
        if (cwd == null || cwd.isBlank()) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, "工作目录不能为空");
        }
        String p = cwd.trim();
        if (p.startsWith("Z:") || p.startsWith("\\\\") || p.startsWith("/mnt/")) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "工作目录必须为 WSL Linux 路径，不接受 Windows 路径: " + p);
        }
        if (!p.startsWith("/")) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, "工作目录必须是绝对路径: " + p);
        }
        Path path = Path.of(p).normalize();
        String root = allowedRoot();
        if (!path.startsWith(root)) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "工作目录必须位于 " + root + " 下: " + path);
        }
        if (!Files.isDirectory(path)) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, "工作目录不存在: " + path);
        }
        return path.toString();
    }

    /** 供 Controller 复用的公开入口（复用会话时需要先规范化 cwd 才能比较）。 */
    public String normalizeCwdPublic(String cwd) {
        return normalizeCwd(cwd);
    }

    private static String normalisedRoot(String cwd) {
        return Path.of(cwd).normalize().toString();
    }

    private static boolean within(String root, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        try {
            return Path.of(path).normalize().startsWith(root);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String pickConfigValue(JsonNode configOptions, String category) {
        if (configOptions == null || !configOptions.isArray()) {
            return null;
        }
        for (JsonNode opt : configOptions) {
            if (category.equals(opt.path("category").asText())) {
                String v = opt.path("currentValue").asText(null);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "\n...(已截断，原长 " + s.length() + " 字符)";
    }

    private static int safeMax(Integer v) {
        return v == null || v <= 0 ? 1 : v;
    }

    // ------------------------------------------------------------- 上下文

    /** 一次执行的运行时上下文：事件序号、日志落库、SSE 推送。 */
    private class RunContext {
        final AgentRun run;
        final AgentSession session;
        final String root;
        /**
         * 这次执行属于哪个任务，手工在控制台跑的执行没有任务，为 null。
         *
         * <p>由 {@code TaskDispatcher} 在 {@code createSession} 之后回填：
         * 建会话时还不知道 runId，建 run 时又已经过了绑定的时机，
         * 所以做成可变字段而不是构造参数。
         */
        volatile Long taskId;
        volatile String taskNo;
        /** 本轮的挂起审批单号，写库的同时留一份在内存，省掉调度器那一次查库。 */
        volatile String pendingApprovalNo;
        final AtomicInteger seq = new AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        /** 剥离 Agent 启动噪音；每 run 一个实例，流式回调是顺序的，无需同步。 */
        final AgentOutputNoise.LeadingFilter noise = new AgentOutputNoise.LeadingFilter();
        volatile AcpClient client;

        RunContext(AgentRun run, AgentSession session, String root) {
            this.run = run;
            this.session = session;
            this.root = root;
        }

        void bindTask(Long taskId, String taskNo) {
            this.taskId = taskId;
            this.taskNo = taskNo;
        }

        void log(String kind, String content) {
            RunEvent event = RunEvent.of(seq.incrementAndGet(), kind, content);
            try {
                AgentRunLog row = new AgentRunLog();
                row.setRunId(run.getId());
                row.setSeq(event.seq());
                row.setKind(kind);
                row.setContent(truncate(content, 100_000));
                row.setCreatedAt(event.at());
                logMapper.insert(row);
            } catch (RuntimeException e) {
                log.warn("写执行日志失败: {}", e.getMessage());
            }
            broadcaster.publish(event, run.getId());
        }

        /** 只推送不落库（用于 token 级流式内容）。 */
        void publish(RunEvent partial) {
            broadcaster.publish(new RunEvent(seq.incrementAndGet(), partial.kind(), partial.content(), partial.at()),
                    run.getId());
        }
    }

    private static class CancelledException extends RuntimeException {
        CancelledException() {
            super("cancelled");
        }
    }
}
