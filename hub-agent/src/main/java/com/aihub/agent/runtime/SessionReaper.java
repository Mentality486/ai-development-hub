package com.aihub.agent.runtime;

import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.mapper.AgentSessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 闲置会话与常驻进程的回收器。
 *
 * <p><b>修的是什么</b>：ACP 会话和 ACP 子进程过去都只增不减。
 * <ul>
 *   <li>{@code agent_session} 每跑一个任务步骤就插一行，run 结束后
 *       {@link AgentExecutionService#execute} 把状态置回 ACTIVE 就再没人管它 ——
 *       全仓只有手工 API 会调 {@code closeSession}。实机查过一次：124 条会话全部
 *       CLOSED，而 {@code closed_at} 精确等于上一次 Hub 启动的时刻，说明它们是
 *       重启时被 {@code closeAllOpenOnStartup} 批量清掉的，不是任务正常收尾关掉的。
 *       两次重启之间积下来的那些，就一直是"打开着"的。</li>
 *   <li>{@link AgentProcessPool} 一个 agentKey 一个常驻进程，设计时就写明
 *       「空闲超时不在本阶段做」。于是一次夜间任务之后，三个 Agent 的子进程
 *       会一直挂着，各自占着内存。</li>
 * </ul>
 *
 * <p><b>为什么不用 {@code OrphanProcessReaper}</b>：那个是启动时扫 {@code ps}
 * 找"不在自己进程树里的 Agent 进程"来杀的，判据是祖先链，不是空闲时长；
 * 它对池里这些<b>合法的</b>常驻进程完全无感。
 *
 * <p><b>为什么不在 {@code execute()} 的 finally 里直接关会话</b>：
 * ACTIVE 的会话允许复用跑下一轮（「即时执行」就是这么用的），收尾即关会让复用失效。
 * 所以分两条路：
 * <ol>
 *   <li><b>确定性收尾</b>：任务进终态时，按 {@code hub_task_agent.session_id}
 *       把本任务建的会话显式关掉（谁建的谁关，见 {@code TaskService#closeParticipants}）。</li>
 *   <li><b>兜底回收</b>：就是本类。抓的是"没有任务认领、又确实闲了很久"的会话，
 *       以及没人再用的子进程。</li>
 * </ol>
 */
@Component
public class SessionReaper {

    private static final Logger log = LoggerFactory.getLogger(SessionReaper.class);

    private final AgentSessionMapper sessionMapper;
    private final AgentExecutionService executionService;
    private final AgentProcessPool pool;

    /**
     * 会话闲置多少分钟后回收。0 或负数 = 关掉这个功能。
     *
     * <p>默认 60 分钟而不是 5 分钟：会话留着是有价值的 —— 同一个工作区上再跑一轮
     * 时 Agent 还带着上一轮的上下文。真正该急的是"泄漏"，而泄漏的量级是小时和天，
     * 不是分钟。设得太小会把正常的多步骤任务拆散。
     */
    @Value("${hub.agent.session-idle-minutes:60}")
    private int sessionIdleMinutes;

    /**
     * 是否回收闲置进程。默认开。
     *
     * <p>不做成"闲置多少分钟"：进程该不该留，唯一判据是「还有没有打开的会话」。
     * 再单独记一个"上次使用时间"必然和库里那份漂开 —— 而会话的闲置时长已经由
     * {@code sessionIdleMinutes} 管着了，进程的生命周期跟着会话走就是最准的。
     */
    @Value("${hub.agent.reap-processes:true}")
    private boolean reapProcesses;

    /** 每轮最多处理几条会话，避免一次回收把数据库和 ACP 连接全占满。 */
    private static final int BATCH = 20;

    public SessionReaper(AgentSessionMapper sessionMapper,
                         AgentExecutionService executionService,
                         AgentProcessPool pool) {
        this.sessionMapper = sessionMapper;
        this.executionService = executionService;
        this.pool = pool;
    }

    /**
     * 回收入口。
     *
     * <p>{@code fixedDelay} 而不是 {@code fixedRate}：上一轮没跑完不该叠下一轮。
     * 初值 3 分钟：启动时 {@code AgentDiscoveryRunner} 正在做首次全量探测，
     * 太早进来会和它抢 ACP 连接。
     *
     * <p>整个方法体包在 try/catch 里，理由和 {@code AgentHealthMonitor#tick} 一样：
     * 抛出去的话这个 {@code @Scheduled} 方法会被 Spring <b>永久停用</b>，
     * 而"回收器悄悄停了"和"没有回收器"在页面上看不出区别，泄漏会无声地回来。
     */
    @Scheduled(fixedDelayString = "${hub.agent.reap-interval-ms:300000}", initialDelay = 180_000)
    public void tick() {
        try {
            reapIdleSessions();
        } catch (RuntimeException e) {
            log.warn("闲置会话回收失败（下轮重试）：{}", e.getMessage());
        }
        try {
            reapIdleProcesses();
        } catch (RuntimeException e) {
            log.warn("闲置进程回收失败（下轮重试）：{}", e.getMessage());
        }
    }

    /**
     * 关掉闲置的会话。包内可见，便于单测直接调。
     *
     * @return 真正关掉的条数
     */
    int reapIdleSessions() {
        if (sessionIdleMinutes <= 0) {
            return 0;
        }
        LocalDateTime before = LocalDateTime.now().minusMinutes(sessionIdleMinutes);
        List<AgentSession> idle = sessionMapper.selectIdle(before, BATCH);
        int closed = 0;
        for (AgentSession s : idle) {
            try {
                if (executionService.closeSessionById(s.getId())) {
                    closed++;
                }
            } catch (RuntimeException e) {
                // 单条失败不能拖垮整轮：可能是 ACP 那边刚好在忙，下一轮再来。
                log.warn("关闭闲置会话 {} 失败（继续下一条）：{}", s.getId(), e.getMessage());
            }
        }
        if (closed > 0) {
            log.info("闲置会话回收：关闭 {} 条（阈值 {} 分钟）", closed, sessionIdleMinutes);
        }
        return closed;
    }

    /**
     * 关掉没人再用的常驻进程。包内可见，便于单测直接调。
     *
     * <p>判据是「该 agentKey 在库里一条打开态会话都没有」。不用"上次用它是多久以前"
     * 另记一份时间戳 —— 库里那份就是唯一事实，两处各记一份必然会漂。
     *
     * @return 关掉的进程数
     */
    int reapIdleProcesses() {
        if (!reapProcesses) {
            return 0;
        }
        int evicted = 0;
        for (String agentKey : pool.runningAgentKeys()) {
            try {
                if (hasOpenSession(agentKey)) {
                    continue;
                }
                // 会话已全关，但这个进程可能刚被拉起来还没建会话（acquire 之后、
                // insert 之前）。用"库里没有打开会话"作为唯一判据时，这个窗口里的
                // 进程会被误杀，而它下一毫秒就要干活了。
                // 代价可接受：误杀只是让下一次执行多花 1–2 秒重新握手，不会失败。
                pool.evict(agentKey);
                evicted++;
                log.info("闲置进程回收：关闭 {} 的常驻进程（已无打开会话）", agentKey);
            } catch (RuntimeException e) {
                log.warn("关闭 {} 的常驻进程失败（继续下一个）：{}", agentKey, e.getMessage());
            }
        }
        return evicted;
    }

    private boolean hasOpenSession(String agentKey) {
        return sessionMapper.selectOpenByKey(agentKey) > 0;
    }
}
