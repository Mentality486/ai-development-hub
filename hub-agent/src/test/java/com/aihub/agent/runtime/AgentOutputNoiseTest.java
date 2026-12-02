package com.aihub.agent.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 启动噪音过滤器。
 *
 * <p>这个类来自两次实测故障：
 * <ol>
 *   <li>Codex 的 ACP 适配器把 stderr 告警当消息内容推过来，output 变成
 *       {@code "Model metadata for ... not found. ...PONG"}，微信上人得自己找答案。</li>
 *   <li>第一版修复用"整行匹配则丢弃"，而 Codex 的告警与正文<b>粘在同一行没有换行</b>，
 *       结果 PONG 跟着被丢了 —— 任务显示成功却没有输出，比原缺陷更糟。
 *       所以这里有一条专门的回归测试盯着"粘连"场景。</li>
 * </ol>
 */
class AgentOutputNoiseTest {

    private static final String CODEX_WARNING =
            "Model metadata for `workbuddy/deepseek-v4.1-flash` not found. "
                    + "Defaulting to fallback metadata; this can degrade performance and cause issues.";

    @Test
    @DisplayName("Codex 告警与正文粘在同一行时，只剥告警，答案必须留下")
    void stripsGluedWarningKeepsAnswer() {
        // 这是 RUN-10031 的真实 output 形态：告警与 PONG 之间没有换行
        String raw = CODEX_WARNING + "PONG";
        assertEquals("PONG", AgentOutputNoise.stripLeading(raw));

        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        String out = f.filter(raw) + f.finish();
        assertEquals("PONG", out);
        assertTrue(f.noticedText().contains("Model metadata"), "被剥掉的告警要能取回用于留痕");
    }

    @Test
    @DisplayName("告警带换行、正文在后：同样只剥告警")
    void stripsWarningWithNewline() {
        String raw = CODEX_WARNING + "\nPONG";
        assertEquals("PONG", AgentOutputNoise.stripLeading(raw));
    }

    @Test
    @DisplayName("流式切片：告警分多片到达，正文分多片到达，拼起来仍是 PONG")
    void handlesChunkedStreaming() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        StringBuilder sb = new StringBuilder();
        // 故意在对 Codex 告警中间切开，模拟真实流式边界
        sb.append(f.filter("Model metadata for `workbuddy/deepseek-v4.1-flash` "));
        sb.append(f.filter("not found. Defaulting to fallback metadata; this can degrade "));
        sb.append(f.filter("performance and cause issues."));
        sb.append(f.filter("PO"));
        sb.append(f.filter("NG"));
        sb.append(f.finish());
        assertEquals("PONG", sb.toString());
    }

    @Test
    @DisplayName("正常回答不能被误判成噪音")
    void keepsNormalAnswer() {
        assertFalse(AgentOutputNoise.isAllNoise("PONG"));
        assertFalse(AgentOutputNoise.isAllNoise("已完成修复，共改动 2 个文件"));
        assertEquals("PONG", AgentOutputNoise.stripLeading("PONG"));
    }

    @Test
    @DisplayName("正文一到就立即透传，不需要等换行或收尾")
    void bodyIsPassedThroughImmediately() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        // 好消息：正文第一片就能立刻吐出去（钉住"不憋正文"这个性质，
        // 而不是把整个回答攒到结束才给前端看）
        assertEquals("PO", f.filter("PO"));
        assertEquals("NG", f.filter("NG"));
        assertEquals("", f.finish());
    }

    @Test
    @DisplayName("整段都是噪音时，正文为空而不是把告警当答案返回")
    void allNoiseYieldsEmptyBody() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        f.filter(CODEX_WARNING + "\n");
        assertEquals("", f.finish());
        assertTrue(f.noticedText().contains("Model metadata"));
    }

    @Test
    @DisplayName("第一行是正文后立刻定案，后续不再过滤（避免误伤正文里讨论告警）")
    void decidesAfterFirstRealLine() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        String first = f.filter("这是回答\n");
        assertEquals("这是回答\n", first);
        // 正文里恰好引用了一句 warning，也不能再被剥掉
        String second = f.filter("warning: 这是我从日志里复述的内容\n");
        assertEquals("warning: 这是我从日志里复述的内容\n", second);
    }

    @Test
    @DisplayName("超长无换行的开头视为正文，不能一直憋在缓冲里")
    void longLeadIsTreatedAsBody() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        String longText = "x".repeat(700);
        assertEquals(longText, f.filter(longText));
        assertEquals("", f.finish());
    }

    @Test
    @DisplayName("noticedText 取走即清空，避免 flush 被调两次时落重复 NOTICE")
    void noticedIsConsumedOnRead() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        f.filter(CODEX_WARNING + "\n");
        f.finish();
        assertTrue(f.noticedText().contains("Model metadata"));
        assertEquals("", f.noticedText());
    }

    @Test
    @DisplayName("多行告警连排：全部剥掉，正文从第一行真正内容开始")
    void stripsMultipleLeadingNoiseLines() {
        assertEquals("答案在这里\n",
                AgentOutputNoise.stripLeading(
                        "Reading additional input from stdin...\n" + CODEX_WARNING + "\n答案在这里\n"));
    }

    @Test
    @DisplayName("Claude 的 unrecognized model 告警按整行剥掉，正文保留")
    void stripsClaudeModelWarning() {
        String raw = "Claude Code doesn't recognize the model \"workbuddy/x\", so it assumes a "
                + "context window of 1m tokens.\n这是正文";
        assertEquals("这是正文", AgentOutputNoise.stripLeading(raw));
    }

    @Test
    @DisplayName("锚点未到达时不提前放行，防止把半条告警当正文吐出去")
    void waitsForEndMarker() {
        AgentOutputNoise.LeadingFilter f = new AgentOutputNoise.LeadingFilter();
        // 只给了告警前半句，锚点 "cause issues." 还没到
        assertEquals("", f.filter("Model metadata for `x` not found. Defaulting to "));
        // 后半句到达后仍应继续扣住
        assertEquals("", f.filter("fallback metadata; this can degrade performance and cause issues."));
        // 正文到了才吐
        assertEquals("PONG", f.filter("PONG"));
        assertEquals("", f.finish());
    }
}
