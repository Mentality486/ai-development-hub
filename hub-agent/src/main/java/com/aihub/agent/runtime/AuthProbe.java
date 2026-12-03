package com.aihub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 认证状态的解析方式。
 *
 * <p>各 CLI 的"我登录了吗"输出格式完全不同，且都不是稳定契约：
 * <ul>
 *   <li>Claude Code：{@code auth status --json} 给 {@code {"loggedIn": true, "authMethod": "..."}}</li>
 *   <li>Codex：{@code login status} 给一句自然语言，只能按关键词判断</li>
 *   <li>OpenCode：{@code auth list} 在无凭据时输出 {@code 0 credentials}，
 *       但它自带免费模型 —— <b>无凭据不等于不能用</b>，把它判成"未认证不可用"会白白排除一个能干活儿的 Agent</li>
 * </ul>
 *
 * <p>判不准时的默认值是 {@link #UNKNOWN}，不是 {@code UNAUTHENTICATED}：
 * 猜错方向的代价不对称 —— 标成"未认证"会让人以为要去登录（其实能跑），
 * 标成"不确定"只会让人多点一次健康检查。
 */
public enum AuthProbe {

    /** 解析 {@code auth status --json} 的 JSON 字段。 */
    CLAUDE_JSON,

    /** 按自然语言关键词判断 {@code login status}。 */
    CODEX_LOGIN,

    /** 解析 {@code auth list}，特别注意"无凭据但可用"这种情形。 */
    OPENCODE_AUTH_LIST,

    /** 没有官方查询入口，或该 Agent 压根不区分认证。 */
    NONE;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 解析结果。与 {@code AgentProbe.AuthInfo} 同形，避免两处判断逻辑漂移。 */
    public record Result(String status, String method, String detail) {

        static Result authenticated(String method) {
            return new Result("AUTHENTICATED", method, null);
        }

        static Result unauthenticated(String detail) {
            return new Result("UNAUTHENTICATED", null, detail);
        }

        static Result unknown(String detail) {
            return new Result("UNKNOWN", null, detail);
        }
    }

    /** 从配置字符串解析，认不出来就回落 {@link #NONE}。 */
    public static AuthProbe of(String text) {
        if (text == null || text.isBlank()) {
            return NONE;
        }
        try {
            return valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return NONE;
        }
    }

    /**
     * 把命令输出解析成认证状态。
     *
     * <p>只做纯字符串/JSON 解析、不抛异常：调用方拿到的是"查不出来的原因"，
     * 而不是一个需要单独 catch 的故障 —— 认证查询失败不该让整个健康检查失败。
     */
    public Result parse(String output) {
        String out = output == null ? "" : output.trim();
        return switch (this) {
            case CLAUDE_JSON -> parseClaude(out);
            case CODEX_LOGIN -> parseCodex(out);
            case OPENCODE_AUTH_LIST -> parseOpenCode(out);
            case NONE -> Result.unknown("该 Agent 类型无官方认证查询入口");
        };
    }

    private static Result parseClaude(String out) {
        if (out.isEmpty()) {
            return Result.unknown("认证查询无输出");
        }
        try {
            JsonNode n = MAPPER.readTree(out);
            boolean loggedIn = n.path("loggedIn").asBoolean(false);
            String method = n.path("authMethod").asText("none");
            return loggedIn ? Result.authenticated(method) : Result.unauthenticated(null);
        } catch (Exception e) {
            return Result.unknown("认证输出不是合法 JSON: " + brief(out));
        }
    }

    private static Result parseCodex(String out) {
        if (out.isEmpty()) {
            return Result.unknown("认证查询无输出");
        }
        String lower = out.toLowerCase();
        // 顺序要紧：先判 "not logged in"，否则 "not logged in" 里也含 "logged in"，
        // 已登出的账号会被判成已登录。
        if (lower.contains("not logged in")) {
            return Result.unauthenticated(null);
        }
        if (lower.contains("logged in")) {
            return Result.authenticated("chatgpt");
        }
        return Result.unknown("无法从输出判断登录状态: " + brief(out));
    }

    private static Result parseOpenCode(String out) {
        if (out.isEmpty()) {
            return Result.unknown("认证查询无输出");
        }
        // 0 credentials 说明没登录过官方账号，但 OpenCode 自带免费模型，仍可执行任务。
        // 所以状态记 UNAUTHENTICATED、detail 里说清楚"仍可用"，避免运维白折腾。
        if (out.contains("0 credentials")) {
            return new Result("UNAUTHENTICATED", null, "无本地凭据，但自带免费模型仍可执行");
        }
        return Result.authenticated("opencode-login");
    }

    private static String brief(String text) {
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() <= 120 ? one : one.substring(0, 120) + "…";
    }
}
