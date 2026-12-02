package com.aihub.memory.service;

import com.aihub.memory.entity.Memory;
import com.aihub.memory.mapper.MemoryMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 记忆召回与拼装。
 *
 * <p>重点测三件事：<b>分层优先级</b>（系统层永远在）、<b>预算控制</b>
 * （不能把记忆全塞进上下文）、<b>失败降级</b>（记忆读挂了不能影响对话）。
 */
class MemoryServiceTest {

    private final MemoryMapper mapper = mock(MemoryMapper.class);
    private final MemoryService service = new MemoryService(mapper);

    private Memory mem(long id, String scope, String key, String title, String content, int imp) {
        Memory m = new Memory();
        m.setId(id);
        m.setScope(scope);
        m.setScopeKey(key);
        m.setTitle(title);
        m.setContent(content);
        m.setImportance(imp);
        m.setStatus(Memory.STATUS_ACTIVE);
        return m;
    }

    @Test
    @DisplayName("没有任何记忆时返回空串，调用方据此不加那一段")
    void emptyReturnsBlank() {
        when(mapper.selectActive(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        String text = service.recall("12", 3L, "claude");
        assertEquals("", text);
    }

    @Test
    @DisplayName("系统层记忆永远注入，哪怕没有用户和项目")
    void systemMemoryAlwaysIncluded() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), eq(Memory.GLOBAL_KEY), anyInt()))
                .thenReturn(List.of(mem(1, Memory.SCOPE_SYSTEM, "global", "统一用 JDK 21", "所有项目都用 JDK 21", 5)));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        String text = service.recall(null, null, null);
        assertTrue(text.contains("统一用 JDK 21"), text);
        assertTrue(text.contains("所有项目都用 JDK 21"), text);
    }

    @Test
    @DisplayName("按三维度取记忆：用户 / 项目 / Agent 各自生效")
    void recallsFromAllThreeDimensions() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt())).thenReturn(List.of());
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());
        when(mapper.selectActive(eq(Memory.SCOPE_USER), eq("12"), anyInt()))
                .thenReturn(List.of(mem(2, Memory.SCOPE_USER, "12", "喜欢直奔结论", "不要客套话", 4)));
        when(mapper.selectActive(eq(Memory.SCOPE_PROJECT), eq("3"), anyInt()))
                .thenReturn(List.of(mem(3, Memory.SCOPE_PROJECT, "3", "PMS 根目录没 pom", "在 pms-server 子目录", 4)));
        when(mapper.selectActive(eq(Memory.SCOPE_AGENT), eq("claude"), anyInt()))
                .thenReturn(List.of(mem(4, Memory.SCOPE_AGENT, "claude", "Claude 会误报认证", "建会话成功不代表能干活", 3)));

        String text = service.recall("12", 3L, "claude");
        assertTrue(text.contains("喜欢直奔结论"), text);
        assertTrue(text.contains("PMS 根目录没 pom"), text);
        assertTrue(text.contains("Claude 会误报认证"), text);
    }

    @Test
    @DisplayName("max_tokens 有限：总长超预算要截断并说明还有多少条没列")
    void truncatesAtBudget() {
        // 每条 500 字，预算 3000，所以最多列出 6 条左右
        Memory[] many = new Memory[12];
        for (int i = 0; i < many.length; i++) {
            many[i] = mem(100 + i, Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY,
                    "条目" + i, "x".repeat(500), 5 - (i % 5));
        }
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt())).thenReturn(List.of(many));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        String text = service.recall(null, null, null);
        assertTrue(text.length() < 4000, "总长应当受控，实际 " + text.length());
        assertTrue(text.contains("因篇幅未列出"), "截断时必须告诉模型还有内容：" + text.substring(Math.max(0, text.length() - 120)));
    }

    @Test
    @DisplayName("单条过长时截断并注明原文更长")
    void shrinksLongItem() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenReturn(List.of(mem(1, Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, "长文档", "y".repeat(2000), 5)));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        String text = service.recall(null, null, null);
        assertTrue(text.contains("原文更长"), text);
        assertTrue(text.length() < 1200, "单条应被截到 500 字左右，实际 " + text.length());
    }

    @Test
    @DisplayName("命中计数失败不影响返回 —— 记忆是增强不是主流程")
    void hitCountFailureIsSwallowed() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenReturn(List.of(mem(1, Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, "t", "c", 5)));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());
        when(mapper.markHits(org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new RuntimeException("数据库连接池耗尽"));

        String text = service.recall(null, null, null);
        assertTrue(text.contains("t"), "即使计数失败，记忆本身仍要返回");
    }

    @Test
    @DisplayName("查询某一层抛异常时跳过该层，其余照常")
    void oneLayerFailureDoesNotBreakAll() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenThrow(new RuntimeException("超时"));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());
        when(mapper.selectActive(eq(Memory.SCOPE_USER), eq("12"), anyInt()))
                .thenReturn(List.of(mem(2, Memory.SCOPE_USER, "12", "用户偏好", "简洁", 4)));

        String text = service.recall("12", null, null);
        assertTrue(text.contains("用户偏好"), "系统层挂了不该连累用户层：" + text);
    }

    @Test
    @DisplayName("命中计数被调用，且只统计真正列出来的条目")
    void marksHitsOnlyForListed() {
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt()))
                .thenReturn(List.of(mem(7, Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, "a", "b", 5)));
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        service.recall(null, null, null);

        // 用 captor 拿实际传入的 id 列表：被截掉没列出的不该算命中，
        // 否则 hit_count 会虚高，"这条记忆有用吗"就失去意义
        ArgumentCaptor<List<Long>> cap = ArgumentCaptor.forClass(List.class);
        verify(mapper).markHits(cap.capture());
        assertEquals(List.of(7L), cap.getValue());
    }

    @Test
    @DisplayName("没有记忆时不调用 markHits")
    void noHitsWhenEmpty() {
        when(mapper.selectActive(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(mapper.selectGeneric(anyString(), anyInt())).thenReturn(List.of());

        service.recall("12", 1L, "claude");
        verify(mapper, never()).markHits(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    @DisplayName("同一记忆被两层同时取到时去重，不重复注入")
    void dedupesAcrossLayers() {
        Memory shared = mem(9, Memory.SCOPE_SYSTEM, "global", "同一条", "内容", 5);
        when(mapper.selectActive(eq(Memory.SCOPE_SYSTEM), anyString(), anyInt())).thenReturn(List.of(shared));
        when(mapper.selectGeneric(eq(Memory.SCOPE_SYSTEM), anyInt())).thenReturn(List.of(shared));

        String text = service.recall(null, null, null);
        int first = text.indexOf("同一条");
        int second = text.indexOf("同一条", first + 1);
        assertEquals(-1, second, "重复注入会让上下文浪费一倍：" + text);
    }
}
