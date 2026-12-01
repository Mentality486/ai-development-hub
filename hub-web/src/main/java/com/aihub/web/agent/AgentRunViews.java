package com.aihub.web.agent;

import com.aihub.agent.entity.AgentRun;
import com.aihub.agent.entity.AgentRunLog;
import com.aihub.agent.entity.AgentSession;
import com.aihub.agent.runtime.RunEvent;
import com.aihub.common.R;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/** 执行相关的视图对象与转换。集中放一处，避免各 Controller 各自拼字段。 */
public final class AgentRunViews {

    private AgentRunViews() {
    }

    /** 会话视图。 */
    public record SessionView(
            String sessionKey,
            String agentKey,
            String agentName,
            String acpSessionId,
            String model,
            String mode,
            String cwd,
            String status,
            String statusLabel,
            Integer runCount,
            String title,
            String lastError,
            LocalDateTime createdAt,
            LocalDateTime lastActiveAt
    ) {
        public static SessionView of(AgentSession s) {
            return new SessionView(
                    s.getSessionKey(), s.getAgentKey(), null, s.getAcpSessionId(),
                    s.getModel(), s.getMode(), s.getCwd(),
                    s.getStatus(), sessionLabel(s.getStatus()),
                    s.getRunCount(), s.getTitle(), s.getLastError(),
                    s.getCreatedAt(), s.getLastActiveAt());
        }

        public static String sessionLabel(String status) {
            if (status == null) {
                return "未知";
            }
            return switch (status) {
                case "CREATED" -> "已创建";
                case "ACTIVE" -> "空闲";
                case "BUSY" -> "执行中";
                case "CLOSED" -> "已关闭";
                case "ERROR" -> "异常";
                default -> status;
            };
        }
    }

    /** 执行记录视图。 */
    public record RunView(
            String runNo,
            String agentKey,
            String status,
            String statusLabel,
            String prompt,
            String output,
            String stopReason,
            String error,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            Integer filesChanged,
            Integer addedLines,
            Integer deletedLines,
            String outOfBoundFiles,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs
    ) {
        public static RunView of(AgentRun r) {
            // prompt 可能很长，列表里只给前 200 字；详情接口给全文
            String shortPrompt = r.getPrompt() == null ? null
                    : (r.getPrompt().length() <= 200 ? r.getPrompt() : r.getPrompt().substring(0, 200) + "…");
            return new RunView(r.getRunNo(), r.getAgentKey(), r.getStatus(), runLabel(r.getStatus()),
                    shortPrompt, null, r.getStopReason(), r.getError(),
                    r.getInputTokens(), r.getOutputTokens(), r.getTotalTokens(),
                    r.getFilesChanged(), r.getAddedLines(), r.getDeletedLines(),
                    r.getOutOfBoundFiles(), r.getStartedAt(), r.getFinishedAt(), r.getDurationMs());
        }

        public static RunView detail(AgentRun r) {
            return new RunView(r.getRunNo(), r.getAgentKey(), r.getStatus(), runLabel(r.getStatus()),
                    r.getPrompt(), r.getOutput(), r.getStopReason(), r.getError(),
                    r.getInputTokens(), r.getOutputTokens(), r.getTotalTokens(),
                    r.getFilesChanged(), r.getAddedLines(), r.getDeletedLines(),
                    r.getOutOfBoundFiles(), r.getStartedAt(), r.getFinishedAt(), r.getDurationMs());
        }

        public static String runLabel(String status) {
            if (status == null) {
                return "未知";
            }
            return switch (status) {
                case "QUEUED" -> "排队中";
                case "RUNNING" -> "执行中";
                case "SUCCESS" -> "成功";
                case "FAILED" -> "失败";
                case "CANCELLED" -> "已取消";
                case "TIMEOUT" -> "超时";
                default -> status;
            };
        }
    }

    /** 日志视图。 */
    public record LogView(Integer seq, String kind, String content, LocalDateTime at) {
        public static LogView of(AgentRunLog l) {
            return new LogView(l.getSeq(), l.getKind(), l.getContent(), l.getCreatedAt());
        }

        public static LogView of(RunEvent e) {
            return new LogView(e.seq(), e.kind(), e.content(), e.at());
        }
    }

    /** 执行统计。 */
    public record RunSummary(long total, long running, long success, long failed, long cancelled) {
    }
}
