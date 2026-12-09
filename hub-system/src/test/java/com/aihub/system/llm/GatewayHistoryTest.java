package com.aihub.system.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 网关带来的 {@code messages} 折不折得对（体检 M6）。
 *
 * <p>这条缺陷的形状是"静默丢上下文"：{@code /v1/chat/completions} 只取最后一条
 * user 装成本轮输入，前面的全丢。中枢自己有一份持久化历史，所以连续对话看不出问题；
 * 只有中枢那份为空时（点了「重新开始」、换了会话、或这段对话比这条链路还早），
 * 用户前面说的话才会真的消失 —— 而模型不会报错，它只是显得"忘了"。
 *
 * <p>所以这里的用例分两类：一是"该保留的保留"（历史真的进来了），
 * 二是"不该进来的别进来"（WeClaw 的 system 人格、tool 角色、重复的当前这句、
 * 无上限的超长历史）。第二类比第一类更重要：接进来一份带 system 的历史，
 * 模型会同时收到两套互相矛盾的人格设定，那个症状比丢上下文更难看懂。
 */
class GatewayHistoryTest {

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String dump(List<LlmClient.Msg> list) {
        List<String> parts = new ArrayList<>();
        for (LlmClient.Msg m : list) {
            parts.add(m.role() + ":" + m.content());
        }
        return String.join(" | ", parts);
    }

    @Test
    @DisplayName("网关的历史要真的进来：只丢历史＝用户前面说的话全没了")
    void keepsTheConversationTheGatewayBrought() {
        List<Map<String, Object>> raw = List.of(
                msg("user", "我在做明景 PMS 的首样测试审批"),
                msg("assistant", "好的，首样测试的审批流我看到有三个节点"),
                msg("user", "合格的时候记录事项能不能不填"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "合格的时候记录事项能不能不填");

        assertEquals("user:我在做明景 PMS 的首样测试审批"
                        + " | assistant:好的，首样测试的审批流我看到有三个节点",
                dump(out),
                "末尾那条就是本轮输入，调用方还会再拼一次，这里必须去掉；"
                        + "去掉之后剩下的那段历史才是本轮真正缺的上下文");
    }

    @Test
    @DisplayName("WeClaw 自己的 system 不能混进来：两套人格设定会让模型精神分裂")
    void dropsForeignSystemPrompt() {
        List<Map<String, Object>> raw = List.of(
                msg("system", "You are a helpful assistant running inside WeClaw."),
                msg("user", "你好"),
                msg("assistant", "你好，我是小明"),
                msg("user", "在吗"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "在吗");

        assertFalse(dump(out).contains("WeClaw"),
                "网关的 system 是它给「通用 agent」写的，跟小明的身份/职责/项目规则无关；"
                        + "混进来模型会收到两套矛盾的设定。实际：" + dump(out));
        assertEquals("user:你好 | assistant:你好，我是小明", dump(out));
    }

    @Test
    @DisplayName("tool 角色一律丢掉：没有配对的 assistant(tool_calls)，上游会直接 400")
    void dropsToolRoles() {
        List<Map<String, Object>> raw = List.of(
                msg("user", "查一下天气"),
                msg("assistant", "我查一下"),
                msg("tool", "{\"temp\": 26}"),
                msg("user", "那明天呢"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "那明天呢");

        assertEquals("user:查一下天气 | assistant:我查一下", dump(out));
    }

    @Test
    @DisplayName("开头不能是 assistant：模型会以为自己在接自己的半句话")
    void startsWithUser() {
        List<Map<String, Object>> raw = List.of(
                msg("assistant", "上次我们说到部署"),
                msg("user", "对，继续"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "对，继续");

        assertTrue(out.isEmpty(),
                "这条 assistant 前面没有 user，接上去模型会以为自己在自言自语。实际：" + dump(out));
    }

    @Test
    @DisplayName("content 是零件数组时只取文字：base64 图片每轮重发一遍会撑爆预算")
    void readsTextPartsOnly() {
        List<Map<String, Object>> raw = new ArrayList<>();
        raw.add(msg("user", "看这张截图"));
        Map<String, Object> parts = new HashMap<>();
        List<Map<String, Object>> arr = new ArrayList<>();
        arr.add(Map.of("type", "text", "text", "报错是这样的"));
        arr.add(Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AAAA")));
        parts.put("role", "assistant");
        parts.put("content", arr);
        raw.add(parts);
        raw.add(msg("user", "怎么修"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "怎么修");

        assertEquals("user:看这张截图 | assistant:报错是这样的", dump(out));
    }

    @Test
    @DisplayName("长历史从最早那头截：越近的话越重要")
    void keepsTheMostRecentWhenTooMany() {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            raw.add(msg(i % 2 == 0 ? "user" : "assistant", "第" + i + "句"));
        }
        raw.add(msg("user", "当前这句"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "当前这句");

        assertTrue(out.size() <= GatewayHistory.MAX_MESSAGES,
                "条数必须封顶，否则 40 条历史会整份塞进请求。实际 " + out.size() + " 条");
        assertEquals("user", out.get(0).role(), "截完还得是 user 开头");
        assertTrue(dump(out).contains("第39句"), "最近的必须还在。实际：" + dump(out));
        assertFalse(dump(out).contains("第0句"), "最早的该被丢掉。实际：" + dump(out));
    }

    @Test
    @DisplayName("字符也要封顶：20 条完全可能等于 200 万字符")
    void capsTotalCharacters() {
        String huge = "x".repeat(60_000);
        List<Map<String, Object>> raw = List.of(
                msg("user", huge),
                msg("assistant", huge),
                msg("user", "当前这句"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "当前这句");

        int total = 0;
        for (LlmClient.Msg m : out) {
            total += m.content().length();
        }
        assertTrue(total <= GatewayHistory.MAX_CHARS + 200,
                "总字符必须压在预算内，实际 " + total);
        assertTrue(dump(out).contains("已截断"),
                "超预算的那条要留下可见的截断痕迹，不能让模型以为开头就是这么写的。实际："
                        + dump(out).substring(0, Math.min(200, dump(out).length())));
    }

    @Test
    @DisplayName("没有 messages 或者只有 system 时不能抛异常")
    void survivesEmptyInput() {
        assertTrue(GatewayHistory.normalize(null, "你好").isEmpty());
        assertTrue(GatewayHistory.normalize(List.of(), "你好").isEmpty());
        assertTrue(GatewayHistory.normalize(
                List.of(msg("system", "只有系统提示")), "你好").isEmpty());
    }

    @Test
    @DisplayName("空白内容不算一条历史")
    void skipsBlankContent() {
        List<Map<String, Object>> raw = List.of(
                msg("user", "先说一句"),
                msg("assistant", "   "),
                msg("user", "再说一句"),
                msg("user", "当前这句"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "当前这句");

        assertEquals("user:先说一句 | user:再说一句", dump(out));
    }

    @Test
    @DisplayName("末尾那句不是本轮输入时不能误删")
    void onlyStripsTheActualCurrentLine() {
        List<Map<String, Object>> raw = List.of(
                msg("user", "第一句"),
                msg("user", "当前这句"));

        List<LlmClient.Msg> out = GatewayHistory.normalize(raw, "当前这句");

        assertEquals("user:第一句", dump(out),
                "只删和本轮输入一样的那条；把别的也删掉等于凭空丢一轮对话");
    }
}
