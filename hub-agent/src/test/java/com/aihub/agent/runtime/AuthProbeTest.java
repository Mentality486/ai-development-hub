package com.aihub.agent.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 认证输出的解析。每条用例的输入都取自对应 CLI 的真实输出形态。
 *
 * <p>这个类存在的理由：判断"Agent 登录了没有"最容易出的错是<b>猜错方向</b>。
 * 把能用的标成不能用，运维会去重装、重登、翻文档，而问题根本不在那儿；
 * 把不能用的标成能用，任务派下去次次失败还没人知道为什么。
 */
class AuthProbeTest {

    @Test
    @DisplayName("Claude 已登录：从 JSON 读 loggedIn 与 authMethod")
    void claudeLoggedIn() {
        AuthProbe.Result r = AuthProbe.CLAUDE_JSON.parse(
                "{\"loggedIn\":true,\"authMethod\":\"oauth_token\"}");
        assertEquals("AUTHENTICATED", r.status());
        assertEquals("oauth_token", r.method());
        assertNull(r.detail());
    }

    @Test
    @DisplayName("Claude 未登录：状态是 UNAUTHENTICATED，不编造 method")
    void claudeLoggedOut() {
        AuthProbe.Result r = AuthProbe.CLAUDE_JSON.parse("{\"loggedIn\":false}");
        assertEquals("UNAUTHENTICATED", r.status());
        assertNull(r.method());
    }

    @Test
    @DisplayName("Claude 输出不是 JSON 时报 UNKNOWN 并带上原文片段")
    void claudeBadJson() {
        AuthProbe.Result r = AuthProbe.CLAUDE_JSON.parse("command not found: claude");
        assertEquals("UNKNOWN", r.status());
        assertTrue(r.detail().contains("command not found"), "要让人看到原始输出，否则无从判断");
    }

    @Test
    @DisplayName("Codex 已登出：'not logged in' 里也含 'logged in'，必须先判否定")
    void codexNotLoggedInWins() {
        AuthProbe.Result r = AuthProbe.CODEX_LOGIN.parse("You are not logged in.");
        assertEquals("UNAUTHENTICATED", r.status(),
                "把 'not logged in' 判成已登录会让任务派给一个用不了的 Agent");
    }

    @Test
    @DisplayName("Codex 已登录")
    void codexLoggedIn() {
        AuthProbe.Result r = AuthProbe.CODEX_LOGIN.parse("You are logged in with ChatGPT.");
        assertEquals("AUTHENTICATED", r.status());
        assertEquals("chatgpt", r.method());
    }

    @Test
    @DisplayName("Codex 输出无法判断时报 UNKNOWN，而不是随便猜一个")
    void codexAmbiguous() {
        AuthProbe.Result r = AuthProbe.CODEX_LOGIN.parse("codex 0.172.0");
        assertEquals("UNKNOWN", r.status());
        assertTrue(r.detail().contains("0.172.0"));
    }

    @Test
    @DisplayName("OpenCode 无凭据：标未认证但说清楚仍可用")
    void opencodeNoCredentialsButUsable() {
        AuthProbe.Result r = AuthProbe.OPENCODE_AUTH_LIST.parse("0 credentials");
        assertEquals("UNAUTHENTICATED", r.status());
        assertTrue(r.detail().contains("仍可执行"),
                "无凭据不等于不能用 —— OpenCode 自带免费模型，不说清楚运维会白折腾");
    }

    @Test
    @DisplayName("OpenCode 有凭据")
    void opencodeHasCredentials() {
        AuthProbe.Result r = AuthProbe.OPENCODE_AUTH_LIST.parse("1 credential (opencode-login)");
        assertEquals("AUTHENTICATED", r.status());
    }

    @Test
    @DisplayName("NONE 明确的说明是无查询入口，不是查询失败")
    void noneIsExplicit() {
        AuthProbe.Result r = AuthProbe.NONE.parse("anything at all");
        assertEquals("UNKNOWN", r.status());
        assertTrue(r.detail().contains("无官方认证查询入口"));
    }

    @Test
    @DisplayName("空输出与 null 都不抛异常")
    void emptyInputIsSafe() {
        assertEquals("UNKNOWN", AuthProbe.CLAUDE_JSON.parse("").status());
        assertEquals("UNKNOWN", AuthProbe.CODEX_LOGIN.parse(null).status());
        assertEquals("UNKNOWN", AuthProbe.OPENCODE_AUTH_LIST.parse("   ").status());
    }

    @Test
    @DisplayName("超长输出被压成一行并截断，避免把整个日志塞进数据库字段")
    void longOutputIsTruncated() {
        String longText = "line\n".repeat(200) + "tail";
        AuthProbe.Result r = AuthProbe.CODEX_LOGIN.parse(longText);
        // 上限是「120 字原文 + 省略号 + 前置说明」，所以按 200 卡而不是 130：
        // 前置的"无法从输出判断登录状态: "本身也算在 detail 里
        assertTrue(r.detail().length() <= 200, "detail 实际长度 " + r.detail().length());
        assertTrue(r.detail().length() < longText.length(), "必须真的变短了");
        assertTrue(!r.detail().contains("\n"), "要压成单行");
    }
}
