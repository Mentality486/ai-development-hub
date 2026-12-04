package com.aihub.memory.service;

import com.aihub.common.MemoryScope;
import com.aihub.memory.entity.Memory;
import com.aihub.memory.mapper.MemoryMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 五层记忆的写入方（S10）。
 *
 * <p>修复前的症状不是"某条写错了"，而是<b>五个层级里只有用户层有写入方</b>：
 * {@code hub_memory} 里 PROJECT/AGENT/TASK/SYSTEM 恒为 0 条，
 * 而 {@link MemoryService#recall} 的读取路径对另外四层一直是有代码的 ——
 * 读得到、从来没有人写，那三层等于从没生效过。
 *
 * <p>所以这里的关键断言是"写进去的 scope 与 scope_key 到底是什么"，
 * 而不是"insert 被调用过"。写错层比不写更糟：它会挤进别的层的召回窗口，
 * 而且页面上看着像"功能正常"。
 */
class MemoryWriterImplTest {

    private final MemoryMapper mapper = mock(MemoryMapper.class);
    private final MemoryService service = new MemoryService(mapper);
    private final MemoryWriterImpl writer = new MemoryWriterImpl(service);

    /** 抓住真正落库的那条 Memory。 */
    private Memory insertCapture() {
        ArgumentCaptor<Memory> captor = ArgumentCaptor.forClass(Memory.class);
        verify(mapper).insert(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("用户层：归属键是登录名，来源与重要度沿用用户亲口交代那一档")
    void userLayerKeepsUserName() {
        assertThat(writer.remember("admin", "以后回答先说结论", "AGENT")).isNull();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.USER);
        assertThat(m.getScopeKey()).isEqualTo("admin");
        assertThat(m.getSource()).isEqualTo(Memory.SOURCE_AGENT);
        assertThat(m.getImportance()).isEqualTo(4);
    }

    @Test
    @DisplayName("项目层：归属键是项目 id，不再写死成用户层")
    void projectLayerUsesProjectId() {
        assertThat(writer.rememberIn(MemoryScope.PROJECT, "1", "明景 PMS 用 JDK 21", "AGENT")).isNull();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.PROJECT);
        assertThat(m.getScopeKey()).isEqualTo("1");
    }

    @Test
    @DisplayName("Agent 层：归属键是 agent_key")
    void agentLayerUsesAgentKey() {
        assertThat(writer.rememberIn(MemoryScope.AGENT, "claude-code", "改 Java 时先看 pom", "AGENT")).isNull();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.AGENT);
        assertThat(m.getScopeKey()).isEqualTo("claude-code");
    }

    @Test
    @DisplayName("任务层：归属键是任务号")
    void taskLayerUsesTaskNo() {
        assertThat(writer.rememberIn(MemoryScope.TASK, "TASK-10001", "这次改了 3 个文件", "AUTO")).isNull();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.TASK);
        assertThat(m.getScopeKey()).isEqualTo("TASK-10001");
    }

    @Test
    @DisplayName("系统层：归属键强制 global，传别的值也不造第二份")
    void systemLayerForcesGlobalKey() {
        assertThat(writer.rememberIn(MemoryScope.SYSTEM, "随便写的", "调度优先看能力匹配度", "MANUAL")).isNull();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.SYSTEM);
        // 传什么都会被扶正：validate 那关只认 global，否则这条根本写不进去
        assertThat(m.getScopeKey()).isEqualTo(MemoryScope.GLOBAL_KEY);
    }

    @Test
    @DisplayName("层级名大小写不敏感")
    void scopeIsCaseInsensitive() {
        assertThat(writer.rememberIn("project", "1", "明景 PMS 用 Maven", "AGENT")).isNull();
        assertThat(insertCapture().getScope()).isEqualTo(MemoryScope.PROJECT);
    }

    @Test
    @DisplayName("非用户层缺归属键：说明原因且不落库")
    void nonUserLayerWithoutKeyIsRejected() {
        String why = writer.rememberIn(MemoryScope.PROJECT, "  ", "随便一句", "AGENT");

        assertThat(why).contains("项目").contains("归属键");
        verify(mapper, never()).insert(any(Memory.class));
    }

    @Test
    @DisplayName("非法层级：说明原因且不落库")
    void unknownScopeIsRejected() {
        String why = writer.rememberIn("PERSONAL", "admin", "随便一句", "AGENT");

        assertThat(why).contains("PERSONAL").contains("不是有效的记忆层级");
        verify(mapper, never()).insert(any(Memory.class));
    }

    @Test
    @DisplayName("用户层缺身份：仍然回原来那句话，不改口径")
    void userLayerWithoutKeyKeepsOldWording() {
        assertThat(writer.remember("", "随便一句", "AGENT"))
                .isEqualTo("取不到你的身份，这条没存。登录后再试一次。");
        verify(mapper, never()).insert(any(Memory.class));
    }

    @Test
    @DisplayName("空内容：说明原因且不落库")
    void blankContentIsRejected() {
        assertThat(writer.rememberIn(MemoryScope.TASK, "TASK-1", "   ", "AUTO"))
                .isEqualTo("没听出要记什么内容。");
        verify(mapper, never()).insert(any(Memory.class));
    }

    @Test
    @DisplayName("自动写入：重要度低一档、来源标 AUTO")
    void autoWriteIsLowerImportance() {
        assertThat(writer.rememberAutoIn(MemoryScope.AGENT, "codex", "这个仓库测试跑得慢")).isTrue();

        Memory m = insertCapture();
        assertThat(m.getImportance()).isEqualTo(3);
        assertThat(m.getSource()).isEqualTo(Memory.SOURCE_AUTO);
    }

    @Test
    @DisplayName("自动写入失败：返回 false，不抛给调用方")
    void autoWriteFailureIsSwallowed() {
        when(mapper.insert(any(Memory.class))).thenThrow(new RuntimeException("数据库炸了"));

        assertThat(writer.rememberAutoIn(MemoryScope.AGENT, "codex", "随便一句")).isFalse();
    }

    @Test
    @DisplayName("手写失败：把原因带回去，让调用方能说给用户听")
    void manualWriteFailureIsReported() {
        when(mapper.insert(any(Memory.class))).thenThrow(new RuntimeException("数据库炸了"));

        assertThat(writer.rememberIn(MemoryScope.TASK, "TASK-1", "随便一句", "AGENT"))
                .contains("存储失败").contains("数据库炸了");
    }

    @Test
    @DisplayName("敏感信息：拒写并且原因原样带出")
    void sensitiveContentIsRefused() {
        String why = writer.rememberIn(MemoryScope.PROJECT, "1",
                "数据库密码：Abc123456", "AGENT");

        assertThat(why).isNotNull().isNotBlank();
        verify(mapper, never()).insert(any(Memory.class));
    }

    @Test
    @DisplayName("旧的两参入口仍然只写用户层 —— 别把默认实现弄成写别的层")
    void legacyEntryPointsStillWriteUserLayer() {
        assertThat(writer.rememberAuto("admin", "用户喜欢先看结论")).isTrue();

        Memory m = insertCapture();
        assertThat(m.getScope()).isEqualTo(MemoryScope.USER);
        assertThat(m.getScopeKey()).isEqualTo("admin");
    }
}
