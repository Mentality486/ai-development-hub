package com.aihub.memory.service;

import com.aihub.common.SettingReader;
import com.aihub.memory.entity.Memory;
import com.aihub.memory.mapper.MemoryMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「系统配置」页里 memory.recall.* 三项是否真的生效。
 *
 * <p>这三个值原来是常量。改成可配置之后最大的风险不是"读不到"，
 * 而是<b>读到了却没用上</b> —— 页面显示 3 条，实际还是按 8 条召回，
 * 用户调完发现提示词一点没变。所以这里不只是断言"调了 mapper 的参数"，
 * 还要断言最终拼出来的文本长度确实跟着变。
 */
class MemoryRecallConfigTest {

    private final MemoryMapper mapper = mock(MemoryMapper.class);

    /** 只实现 getIfAvailable 的 ObjectProvider —— 生产代码只用这一个方法。 */
    private static ObjectProvider<SettingReader> provider(SettingReader reader) {
        return new ObjectProvider<>() {
            @Override
            public SettingReader getObject(Object... args) {
                return reader;
            }

            @Override
            public SettingReader getIfAvailable() {
                return reader;
            }

            @Override
            public SettingReader getIfUnique() {
                return reader;
            }

            @Override
            public SettingReader getObject() {
                return reader;
            }
        };
    }

    /** 按 key 返回固定值的 reader。 */
    private static SettingReader readerOf(int perScope, int itemChars, int totalChars) {
        return new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                return switch (key) {
                    case com.aihub.common.SettingKeys.MEMORY_PER_SCOPE -> perScope;
                    case com.aihub.common.SettingKeys.MEMORY_ITEM_CHARS -> itemChars;
                    case com.aihub.common.SettingKeys.MEMORY_TOTAL_CHARS -> totalChars;
                    default -> fallback;
                };
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return fallback;
            }
        };
    }

    private Memory mem(long id, String title, String content) {
        Memory m = new Memory();
        m.setId(id);
        m.setScope(Memory.SCOPE_SYSTEM);
        m.setScopeKey(Memory.GLOBAL_KEY);
        m.setTitle(title);
        m.setContent(content);
        m.setImportance(3);
        m.setStatus(Memory.STATUS_ACTIVE);
        return m;
    }

    private void stubOneMemory() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenReturn(List.of(mem(1L, "口径", "金额一律用分存储")));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());
    }

    @Test
    @DisplayName("每层条数按配置传给 mapper，而不是写死的 8")
    void perScopeLimitComesFromConfig() {
        stubOneMemory();
        MemoryService svc = new MemoryService(mapper, provider(readerOf(3, 500, 3000)));
        svc.recall(null, null, null);
        verify(mapper).selectActive(Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, 3);
        verify(mapper).selectGeneric(Memory.SCOPE_SYSTEM, 3);
    }

    @Test
    @DisplayName("单条截断长度按配置生效，最终文本随之变短")
    void itemCharsAffectsFinalText() {
        String longText = "这".repeat(200);
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenReturn(List.of(mem(1L, "长文", longText)));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        MemoryService shortCut = new MemoryService(mapper, provider(readerOf(8, 50, 3000)));
        String text = shortCut.recall(null, null, null);

        // 50 字正文 + 标题前缀 + 省略提示
        assertThat(text).contains("…（原文更长）");
        assertThat(text).doesNotContain("这".repeat(51));
    }

    @Test
    @DisplayName("总预算调小后只列得下一部分，并注明还有几条")
    void totalCharsBudgetIsRespected() {
        List<Memory> many = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            many.add(mem(i, "条目" + i, "内容".repeat(20)));
        }
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt())).thenReturn(many);
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        MemoryService svc = new MemoryService(mapper, provider(readerOf(8, 500, 60)));
        String text = svc.recall(null, null, null);

        assertThat(text).contains("条记忆因篇幅未列出");
    }

    @Test
    @DisplayName("没有 SettingReader 时退回常量默认值，不会一条记忆都不给")
    void fallsBackToConstantsWhenNoReader() {
        stubOneMemory();
        MemoryService svc = new MemoryService(mapper, provider(null));
        String text = svc.recall(null, null, null);
        assertThat(text).contains("金额一律用分存储");
        verify(mapper).selectActive(Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, 8);
    }

    @Test
    @DisplayName("配置写成 0 或负数时不让召回直接瘫痪")
    void nonPositiveConfigIsClampedToOne() {
        stubOneMemory();
        MemoryService svc = new MemoryService(mapper, provider(readerOf(0, 0, 0)));
        svc.recall(null, null, null);
        // 0 条会变成"什么都不取"，负数字符串截断会抛异常 —— 两者都必须兜住
        verify(mapper).selectActive(Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, 1);
        verify(mapper, never()).selectActive(anyString(), anyString(), eq(0));
    }
}
