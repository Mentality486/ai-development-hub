package com.aihub.web.agent;

import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentRunLog;
import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.mapper.AgentRunLogMapper;
import com.aihub.agent.mapper.AgentRunMapper;
import com.aihub.agent.mapper.AgentSessionMapper;
import com.aihub.agent.runtime.AgentExecutionService;
import com.aihub.agent.runtime.RunEvent;
import com.aihub.agent.runtime.RunEventBroadcaster;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.R;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.web.agent.AgentRunViews.LogView;
import com.aihub.web.agent.AgentRunViews.RunSummary;
import com.aihub.web.agent.AgentRunViews.RunView;
import com.aihub.web.agent.AgentRunViews.SessionView;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;

/**
 * Agent 执行 API：建会话 → 发指令 → 看流式日志 → 取消。
 *
 * <p>交互设计取向是"少点几下"：建会话与执行可以一步完成（exec 接口不传 sessionKey 就自动建一个），
 * 前端不必先创建会话再执行。
 */
@RestController
@RequestMapping("/api/agent-runs")
public class AgentRunController {

    private final AgentExecutionService executionService;
    private final AgentSessionMapper sessionMapper;
    private final AgentRunMapper runMapper;
    private final AgentRunLogMapper logMapper;
    private final RunEventBroadcaster broadcaster;
    private final AuditService audit;

    public AgentRunController(AgentExecutionService executionService,
                              AgentSessionMapper sessionMapper,
                              AgentRunMapper runMapper,
                              AgentRunLogMapper logMapper,
                              RunEventBroadcaster broadcaster,
                              AuditService audit) {
        this.executionService = executionService;
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.logMapper = logMapper;
        this.broadcaster = broadcaster;
        this.audit = audit;
    }

    // ---------------------------------------------------------- 会话

    @GetMapping("/sessions")
    public R<List<SessionView>> sessions(@RequestParam(defaultValue = "50") int limit) {
        return R.ok(sessionMapper.selectRecent(Math.min(limit, 200)).stream()
                .map(SessionView::of).toList());
    }

    @GetMapping("/sessions/{sessionKey}")
    public R<SessionView> session(@PathVariable String sessionKey) {
        AgentSession s = sessionMapper.selectByKey(sessionKey);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        return R.ok(SessionView.of(s));
    }

    public record CreateSessionRequest(String agentKey, String cwd, String title) {
    }

    @PostMapping("/sessions")
    public R<SessionView> createSession(@RequestBody CreateSessionRequest req) {
        return R.ok(SessionView.of(
                executionService.createSession(req.agentKey(), req.cwd(), req.title())));
    }

    @DeleteMapping("/sessions/{sessionKey}")
    public R<Void> closeSession(@PathVariable String sessionKey) {
        executionService.closeSession(sessionKey);
        return R.ok();
    }

    // ---------------------------------------------------------- 执行

    public record ExecRequest(String agentKey, String cwd, String sessionKey, String prompt) {
    }

    /**
     * 一步执行：给 agentKey 和 cwd 就够，会话自动复用或新建。
     * 前端只需要"选 Agent、选目录、写指令、点执行"四个动作。
     */
    @PostMapping("/exec")
    public R<RunView> exec(@RequestBody ExecRequest req) {
        if (req.prompt() == null || req.prompt().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "指令不能为空");
        }
        String sessionKey = req.sessionKey();
        if (sessionKey == null || sessionKey.isBlank()) {
            // 复用该 Agent 在同一个 cwd 下的空闲会话，避免每执行一次就多一个会话
            AgentSession reusable = findReusable(req.agentKey(), executionService.normalizeCwdPublic(req.cwd()));
            if (reusable != null) {
                sessionKey = reusable.getSessionKey();
            } else {
                sessionKey = executionService.createSession(req.agentKey(), req.cwd(), "即时执行").getSessionKey();
            }
        }
        AgentRun run = executionService.startRun(sessionKey, req.prompt());
        // 从这里开始 Agent 会真的去动文件，必须留痕。记的是"谁让哪个 Agent 在哪个目录干了什么"，
        // 光有 runNo 不够 —— 事后追责要能直接看到命令原文和目录。
        audit.ok(AuditLog.ACTION_EXECUTE, AuditLog.TARGET_AGENT, run.getRunNo(),
                "向 " + req.agentKey() + " 下发指令，工作目录 " + req.cwd()
                        + "：" + truncate(req.prompt(), 300));
        return R.ok(RunView.of(run), "已开始执行 " + run.getRunNo());
    }

    @GetMapping("/list")
    public R<List<RunView>> list(@RequestParam(defaultValue = "20") int limit) {
        return R.ok(runMapper.selectRecent(Math.min(limit, 100)).stream()
                .map(RunView::of).toList(), "list");
    }

    @GetMapping("/{runNo}")
    public R<RunView> detail(@PathVariable String runNo) {
        return R.ok(RunView.detail(requireRun(runNo)));
    }

    @GetMapping("/{runNo}/logs")
    public R<List<LogView>> logs(@PathVariable String runNo,
                                 @RequestParam(defaultValue = "2000") int limit) {
        AgentRun run = requireRun(runNo);
        return R.ok(logMapper.selectByRun(run.getId(), Math.min(limit, 5000)).stream()
                .map(LogView::of).toList());
    }

    @PostMapping("/{runNo}/cancel")
    public R<Void> cancel(@PathVariable String runNo) {
        AgentRun run = requireRun(runNo);
        executionService.cancel(run.getId());
        // 取消也要记：中途终止是人为干预，复盘时"为什么这次没跑完"必须能查到是谁停的
        audit.ok(AuditLog.ACTION_CANCEL, AuditLog.TARGET_AGENT, runNo,
                "取消了执行 " + runNo + "（" + run.getAgentKey() + "）");
        return R.ok(null, "已发送取消请求");
    }

    public record SummaryResult(RunSummary summary, int runningProcesses) {
    }

    @GetMapping("/summary")
    public R<SummaryResult> summary() {
        List<AgentRun> recent = runMapper.selectRecent(500);
        long success = recent.stream().filter(r -> AgentRun.STATUS_SUCCESS.equals(r.getStatus())).count();
        long failed = recent.stream().filter(r -> AgentRun.STATUS_FAILED.equals(r.getStatus())).count();
        long cancelled = recent.stream()
                .filter(r -> AgentRun.STATUS_CANCELLED.equals(r.getStatus())
                        || AgentRun.STATUS_TIMEOUT.equals(r.getStatus())).count();
        long running = recent.stream().filter(r -> AgentRun.STATUS_RUNNING.equals(r.getStatus())).count();
        return R.ok(new SummaryResult(
                new RunSummary(recent.size(), running, success, failed, cancelled), runMapper.countRunning()),
                "summary");
    }

    // ---------------------------------------------------------- SSE

    /**
     * 流式订阅某次执行的日志。
     *
     * <p>先回放库里已有的，再接实时推送——这样刷新页面、或执行已经开始一会儿再进来，
     * 都能看到完整的执行过程，不会只剩后半截。
     */
    @GetMapping(value = "/{runNo}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String runNo) {
        AgentRun run = requireRun(runNo);
        SseEmitter emitter = broadcaster.subscribe(run.getId());
        try {
            List<AgentRunLog> history = logMapper.selectByRun(run.getId(), 5000);
            for (AgentRunLog l : history) {
                emitter.send(SseEmitter.event()
                        .name(l.getKind())
                        .id(String.valueOf(l.getSeq()))
                        .data(LogView.of(l)));
            }
            // 已结束的执行没有后续事件了，回放完直接关掉，否则前端会一直挂着等
            if (run.isTerminal()) {
                emitter.send(SseEmitter.event().name("DONE").data(RunView.detail(run)));
                emitter.complete();
            }
        } catch (IOException e) {
            emitter.completeWithError(e);
        }
        return emitter;
    }

    // ---------------------------------------------------------- 内部

    private AgentRun requireRun(String runNo) {
        AgentRun run = runMapper.selectByNo(runNo);
        if (run == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "执行记录不存在: " + runNo);
        }
        return run;
    }

    /** 审计只存摘要，太长的指令截断 —— 但保留开头，够用来辨认是哪个任务。 */
    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private AgentSession findReusable(String agentKey, String cwd) {
        if (agentKey == null || agentKey.isBlank()) {
            return null;
        }
        return sessionMapper.selectRecent(100).stream()
                .filter(s -> agentKey.equals(s.getAgentKey()))
                .filter(s -> cwd.equals(s.getCwd()))
                .filter(AgentSession::canAcceptRun)
                .findFirst().orElse(null);
    }
}
