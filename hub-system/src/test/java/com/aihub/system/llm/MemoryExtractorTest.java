package com.aihub.system.llm;

import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动沉淀的提炼器。
 *
 * <p>这些用例锁的是"什么时候<b>不该</b>调模型"——它每轮都会跑，判错一次就是
 * 每轮多花一笔钱，而且会在用户没要求的情况下往记忆表里塞东西。
 * 至于提炼得准不准，那不是单测能担保的（取决于模型），只能靠提示词和实跑观察。
 */
class MemoryExtractorTest {

    /** 记录被调了几次，用来断言"根本没调"。 */
    private static final class CountingLlm extends LlmClient {
        int calls;
        String next = "NONE";

        CountingLlm() {
            super(null, null, null);
        }

        @Override
        public Result chat(String providerKey, String model, String systemPrompt, String userPrompt) {
            calls++;
            return new Result(next, providerKey, model, 10, 5, 0, 1L);
        }
    }

    private static SettingReader settings(boolean enabled, int minChars) {
        return new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return SettingKeys.MEMORY_AUTO_MIN_CHARS.equals(key) ? minChars : fallback;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return SettingKeys.MEMORY_AUTO_ENABLED.equals(key) ? enabled : fallback;
            }
        };
    }

    @Test
    void skipsEntirelyWhenDisabled() {
        CountingLlm llm = new CountingLlm();
        MemoryExtractor ex = new MemoryExtractor(llm, settings(false, 1), null);

        assertNull(ex.extract(null, null, "admin", "这是一句足够长的话，值得记一下", "好的"));
        assertEquals(0, llm.calls, "关掉之后一次模型都不该调");
    }

    @Test
    void skipsShortReplies() {
        CountingLlm llm = new CountingLlm();
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 12), null);

        // 「好」「继续」这类：提炼不出东西，白花一次调用
        assertNull(ex.extract(null, null, "admin", "好", "好的"));
        assertNull(ex.extract(null, null, "admin", "继续", "…"));
        assertEquals(0, llm.calls);
    }

    @Test
    void skipsWhenNoUserKey() {
        CountingLlm llm = new CountingLlm();
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 1), null);

        assertNull(ex.extract(null, null, null, "这是一句足够长的话", "好的"));
        assertNull(ex.extract(null, null, "  ", "这是一句足够长的话", "好的"));
        assertEquals(0, llm.calls, "没有归属就不该记 —— 否则会记成全体共享");
    }

    @Test
    void returnsNullWhenModelSaysNothing() {
        CountingLlm llm = new CountingLlm();
        llm.next = "NONE";
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 1), null);

        assertNull(ex.extract(null, null, "admin", "这是一句足够长的话", "好的"));
        assertEquals(1, llm.calls);
    }

    @Test
    void stripsPrefixAndQuotes() {
        CountingLlm llm = new CountingLlm();
        llm.next = "「记忆：用户偏好先给结论」";
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 1), null);

        assertEquals("用户偏好先给结论", ex.extract(null, null, "admin", "先说结论，别铺垫", "好的"));
    }

    @Test
    void takesFirstLineOnly() {
        CountingLlm llm = new CountingLlm();
        llm.next = "用户偏好先给结论\n因为前面铺垫太长他会跳过去";
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 1), null);

        assertEquals("用户偏好先给结论", ex.extract(null, null, "admin", "先说结论，别铺垫", "好的"));
    }

    /**
     * 同一件事说了两遍不该存两条。
     *
     * <p>记忆召回每层只取 {@code memory.recall.per-scope} 条（默认 8），
     * 重复条目会把真正有用的挤出去 —— 表现是"我明明让它记住过，它又说不知道"。
     */
    @Test
    void deduplicatesWithinSameUser() {
        CountingLlm llm = new CountingLlm();
        llm.next = "用户偏好先给结论";
        MemoryExtractor ex = new MemoryExtractor(llm, settings(true, 1), null);

        assertEquals("用户偏好先给结论", ex.extract(null, null, "admin", "先说结论，别铺垫", "好的"));
        // 标点与空白不同的同一句
        assertNull(ex.extract(null, null, "admin", "先说结论！别铺垫。", "好的"));
        // 换个人说的同样的偏好，要能各自记下来
        assertEquals("用户偏好先给结论",
                ex.extract(null, null, "lizhuozhuang", "先说结论，别铺垫", "好的"));
    }

    @Test
    void toleratesNullSettings() {
        CountingLlm llm = new CountingLlm();
        llm.next = "NONE";
        MemoryExtractor ex = new MemoryExtractor(llm, null, null);

        // 没有设置服务时按默认开（enabled 默认 true），不抛异常
        assertTrue(ex.enabled());
        assertNull(ex.extract(null, null, "admin", "这是一句足够长的话，值得记", "好的"));
    }
}
