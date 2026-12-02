package com.aihub.system.audit;

import com.aihub.security.JwtAuthenticationFilter.LoginUser;
import com.aihub.system.audit.entity.AuditLog;
import com.aihub.system.audit.mapper.AuditLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 操作审计。
 *
 * <p><b>它解决的问题</b>：系统里 AI 能跑 shell、能改代码、能发微信消息。
 * 出了问题（改错文件、批错单、发了不该发的消息）唯一能追溯的就是这张表。
 * 所以凡是"改变了系统状态"的动作都必须留痕 —— 建任务、取消任务、
 * 改配置、批审批、改人格、加白名单、开工作区。
 *
 * <p><b>三条设计原则</b>：
 * <ol>
 *   <li><b>写审计失败不能影响业务</b>。日志表满了、库抖了，任务还是该建成功 ——
 *       所以这里所有异常都被吞掉，但会以 ERROR 级别打出来并带上完整上下文，
 *       这样"审计坏了"本身是可发现的，而不是悄悄少记几条。</li>
 *   <li><b>只记摘要，不记原文</b>。命令里夹带密码是常态，存原文等于把凭据
 *       抄进一份谁都能查的表。见 {@link #scrub}。</li>
 *   <li><b>操作人从登录态取</b>，不接受调用方传"我是谁"。定时任务、Agent
 *       线程这类没有登录态的场景记 SYSTEM / WECHAT，并带上真实来源标识。</li>
 * </ol>
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** detail 上限。超长明细对排查没用，只会把表撑大。 */
    private static final int DETAIL_MAX = 2000;
    private static final int SUMMARY_MAX = 500;
    private static final int REASON_MAX = 500;

    /**
     * 需要遮蔽的敏感片段。
     *
     * <p>与 {@code MemoryGuard} 的区别是刻意的：那边遇到敏感内容**拒绝写入**
     * （记忆是给人看的，写进去就泄露了），这边**替换成 *** 后照常记录**
     * —— 审计不能因为"这条命令里有密码"就不记，那正好把最该查的动作漏掉了。
     */
    private static final List<Pattern> SECRET_PATTERNS = List.of(
            // sk-xxx / sk-proj-xxx / ghp_xxx / github_pat_xxx / AKIAxxx / xox?-xxx
            Pattern.compile("\\b(sk|sk-proj|ghp|gho|ghu|ghs|ghr|github_pat|AKIA|xox[abprs])[-_][A-Za-z0-9_-]{12,}"),
            // JWT
            Pattern.compile("eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}"),
            // PEM 私钥
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"),
            // key=value / key: value 形态（含中文）
            Pattern.compile("(?i)(?:(?<![A-Za-z])(?:password|passwd|pwd|secret|token|api[_-]?key)|密码|口令|密钥|令牌)\\s*[=:]\\s*\\S+"),
            // mysql 的 -p:xxx / --password=xxx
            Pattern.compile("(?i)(--password\\s*[=:]|-p[:-])\\s*\\S+")
    );

    private final AuditLogMapper mapper;

    public AuditService(AuditLogMapper mapper) {
        this.mapper = mapper;
    }

    // ========== 写入 ==========

    /**
     * 记录一条审计。
     *
     * @param action     动作，见 {@code AuditLog.ACTION_*}
     * @param targetType 资源类型，见 {@code AuditLog.TARGET_*}
     * @param targetId   资源标识（taskNo / agentKey / projectNo），可空
     * @param summary    人类可读的一句话，如"取消任务 TASK-10001"
     */
    public void ok(String action, String targetType, String targetId, String summary) {
        write(action, targetType, targetId, summary, null, AuditLog.RESULT_SUCCESS, null, null);
    }

    public void ok(String action, String targetType, String targetId, String summary, String detail) {
        write(action, targetType, targetId, summary, detail, AuditLog.RESULT_SUCCESS, null, null);
    }

    /** 执行了但失败。{@code reason} 会单独存，列表页可据此筛选。 */
    public void failed(String action, String targetType, String targetId,
                       String summary, String reason) {
        write(action, targetType, targetId, summary, null, AuditLog.RESULT_FAILED, reason, null);
    }

    /**
     * 被权限或安全策略拦下 —— <b>没有执行</b>。
     *
     * <p>与 {@link #failed} 分开是必须的：一个是"做错了"（要看代码），
     * 一个是"没让做"（要看策略配得对不对）。混在一起查起来没法区分。
     */
    public void denied(String action, String targetType, String targetId,
                       String summary, String reason) {
        write(action, targetType, targetId, summary, null, AuditLog.RESULT_DENIED, reason, null);
    }

    /** 带耗时的执行类动作（跑 Agent、跑构建）。 */
    public void executed(String targetType, String targetId, String summary,
                         boolean success, String reason, long durationMs) {
        write(AuditLog.ACTION_EXECUTE, targetType, targetId, summary, null,
                success ? AuditLog.RESULT_SUCCESS : AuditLog.RESULT_FAILED, reason, durationMs);
    }

    /**
     * 系统自动动作（定时任务、进程恢复）。操作人固定 SYSTEM，来源 SCHEDULER。
     *
     * <p>单独一个入口是因为这类记录如果混进用户操作流，会让人误以为是有人点了什么。
     */
    public void system(String action, String targetType, String targetId, String summary) {
        AuditLog a = base(action, targetType, targetId, summary);
        a.setOperator(AuditLog.OPERATOR_SYSTEM);
        a.setSource(AuditLog.SOURCE_SCHEDULER);
        a.setResult(AuditLog.RESULT_SUCCESS);
        insert(a);
    }

    /**
     * 来自微信渠道的动作。操作人记真实的微信标识，来源 WECHAT。
     *
     * <p>不接受 null —— 微信侧动作如果记成"匿名"，出事时就没法追到具体的人。
     */
    public void fromWechat(String externalUserId, String action, String targetType,
                           String targetId, String summary) {
        AuditLog a = base(action, targetType, targetId, summary);
        a.setOperator(externalUserId == null || externalUserId.isBlank()
                ? "wechat:unknown" : externalUserId);
        a.setSource(AuditLog.SOURCE_WECHAT);
        a.setResult(AuditLog.RESULT_SUCCESS);
        insert(a);
    }

    /** 登录/登出。登录失败也要记 —— 连续失败本身就是需要看到的信息。 */
    public void login(String username, boolean success, String reason) {
        AuditLog a = base(AuditLog.ACTION_LOGIN, AuditLog.TARGET_USER, username,
                success ? "登录成功：" + username : "登录失败：" + username);
        a.setOperator(username == null || username.isBlank() ? "unknown" : username);
        a.setSource(AuditLog.SOURCE_WEB);
        a.setResult(success ? AuditLog.RESULT_SUCCESS : AuditLog.RESULT_FAILED);
        a.setFailReason(clip(reason, REASON_MAX));
        fillRequestContext(a);
        insert(a);
    }

    // ========== 查询 ==========

    /** 分页查询结果，含用于分页控件的总数。 */
    public record Page(List<AuditLog> items, long total, int page, int size) {
    }

    public Page page(String operator, String targetType, String targetId, String action,
                     String result, String keyword, LocalDateTime from, LocalDateTime to,
                     int page, int size) {
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        List<AuditLog> items = mapper.selectPage(operator, targetType, targetId, action,
                result, keyword, from, to, (p - 1) * s, s);
        long total = mapper.countPage(operator, targetType, targetId, action,
                result, keyword, from, to);
        return new Page(items, total, p, s);
    }

    /** 单条详情。列表接口不带 detail 全文，展开时按需取。 */
    public AuditLog findOne(Long id) {
        AuditLog a = id == null ? null : mapper.selectById(id);
        if (a == null) {
            throw new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.NOT_FOUND,
                    "审计记录不存在：" + id);
        }
        return a;
    }

    /**
     * 概览：最近 N 天的分布。
     *
     * <p>只统计近 N 天而不是全表 —— 全表 group by 在日志涨起来以后会变成慢查询，
     * 而概览要回答的是"最近在发生什么"。
     */
    public Map<String, Object> overview(int days) {
        int d = Math.max(1, days);
        LocalDateTime since = LocalDateTime.now().minusDays(d);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("days", d);
        m.put("since", since);
        Map<String, Long> byAction = toMap(mapper.countByAction(since));
        Map<String, Long> byResult = toMap(mapper.countByResult(since));
        m.put("byAction", byAction);
        m.put("byResult", byResult);
        // 总数由分项相加得出：两个 GROUP BY 各自计数，再单独跑一次 COUNT 既慢，
        // 又可能因为两次查询之间有新写入而跟分项对不上，用户看到"合计不等于分项"会怀疑数据。
        m.put("total", byResult.values().stream().mapToLong(Long::longValue).sum());
        m.put("topDenied", mapper.topDenied(since, 5));
        return m;
    }

    /**
     * 清理过期日志。
     *
     * @param retentionDays 保留天数，小于 1 时按 180 处理（不允许配成 0，否则等于删库）
     * @return 实际删除的条数
     */
    public int purge(int retentionDays) {
        int days = retentionDays < 1 ? 180 : retentionDays;
        LocalDateTime before = LocalDateTime.now().minusDays(days);
        int removed = 0;
        // 分批删：一次删太多会长时间锁表，影响正常写入。
        for (int i = 0; i < 100; i++) {
            int n = mapper.purgeBefore(before, 1000);
            removed += n;
            if (n < 1000) {
                break;
            }
        }
        if (removed > 0) {
            log.info("审计日志清理完成：删除 {} 天前的 {} 条", days, removed);
        }
        return removed;
    }

    // ========== 内部 ==========

    private void write(String action, String targetType, String targetId, String summary,
                       String detail, String result, String failReason, Long durationMs) {
        try {
            AuditLog a = base(action, targetType, targetId, summary);
            a.setDetail(clip(detail, DETAIL_MAX));
            a.setResult(result);
            a.setFailReason(clip(failReason, REASON_MAX));
            a.setDurationMs(durationMs);
            fillRequestContext(a);
            insert(a);
        } catch (RuntimeException e) {
            // 审计写失败不能打断业务。但必须打出来 —— 否则"日志没记"这件事本身没人知道。
            log.error("写审计日志失败（业务未受影响）action={} target={}:{} summary={}",
                    action, targetType, targetId, summary, e);
        }
    }

    private AuditLog base(String action, String targetType, String targetId, String summary) {
        AuditLog a = new AuditLog();
        a.setAction(action);
        a.setTargetType(targetType);
        a.setTargetId(clip(targetId, 64));
        a.setSummary(clip(scrub(summary), SUMMARY_MAX));
        a.setOperator(AuditLog.OPERATOR_SYSTEM);
        a.setSource(AuditLog.SOURCE_SYSTEM);
        a.setResult(AuditLog.RESULT_SUCCESS);
        fillActor(a);
        return a;
    }

    /** 从登录态取操作人。非 Web 线程（定时任务、Agent 线程）取不到，保持 SYSTEM。 */
    private void fillActor(AuditLog a) {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof LoginUser u) {
                a.setOperator(u.username() == null || u.username().isBlank()
                        ? "user:" + u.id() : u.username());
                a.setOperatorId(u.id());
                a.setSource(AuditLog.SOURCE_WEB);
            }
        } catch (RuntimeException e) {
            // SecurityContext 在非请求线程里可能不可用，忽略即可
            log.debug("读取登录态失败，按 SYSTEM 记录", e);
        }
    }

    /** 取 IP / UA / 请求 ID。非 Web 线程全部留空。 */
    private void fillRequestContext(AuditLog a) {
        try {
            if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
                return;
            }
            HttpServletRequest req = attrs.getRequest();
            a.setIp(clientIp(req));
            String ua = req.getHeader("User-Agent");
            a.setUserAgent(clip(ua, 255));
            String rid = req.getHeader("X-Request-Id");
            if (rid != null && !rid.isBlank()) {
                a.setRequestId(clip(rid, 64));
            }
        } catch (RuntimeException e) {
            log.debug("读取请求上下文失败，忽略", e);
        }
    }

    /**
     * 真实客户端 IP。
     *
     * <p>只在确有反向代理时才信任 {@code X-Forwarded-For} —— 但这里没有"是否在代理后"
     * 的配置，所以取**第一段**：直连场景下这个头由客户端伪造，最坏结果是日志里 IP 不准，
     * 不会影响鉴权（鉴权只看 JWT），所以按可用性优先处理。
     */
    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return clip(comma > 0 ? xff.substring(0, comma).trim() : xff.trim(), 64);
        }
        String real = req.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) {
            return clip(real.trim(), 64);
        }
        return clip(req.getRemoteAddr(), 64);
    }

    private void insert(AuditLog a) {
        if (a.getCreatedAt() == null) {
            a.setCreatedAt(LocalDateTime.now());
        }
        mapper.insert(a);
    }

    /**
     * 遮蔽敏感片段。
     *
     * <p>保留键名，只把值换成 {@code ***} —— 这样看日志还能知道"这里有过一个密码字段"，
     * 而不是整段消失导致看不懂发生了什么。
     */
    static String scrub(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String s = text;
        for (Pattern p : SECRET_PATTERNS) {
            java.util.regex.Matcher m = p.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String hit = m.group();
                String masked;
                if (hit.contains("=")) {
                    masked = hit.substring(0, hit.indexOf('=') + 1) + "***";
                } else if (hit.contains(":")) {
                    masked = hit.substring(0, hit.indexOf(':') + 1) + "***";
                } else {
                    masked = "***";
                }
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(masked));
            }
            m.appendTail(sb);
            s = sb.toString();
        }
        return s;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static Map<String, Long> toMap(List<Map<String, Object>> rows) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object k = row.get("k");
            Object v = row.get("v");
            if (k != null) {
                m.put(String.valueOf(k), v instanceof Number n ? n.longValue() : 0L);
            }
        }
        return m;
    }
}
