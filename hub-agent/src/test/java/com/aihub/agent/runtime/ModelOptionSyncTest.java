package com.aihub.agent.runtime;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.agent.mapper.ModelOptionMapper;

/**
 * 换供应商后模型清单与 override 的自动收敛。
 *
 * <p>这个测试锁住一个真实故障：中转从直连 DeepSeek 换成 magpie 后，Codex 因为
 * {@code model_override=deepseek-v4-pro} 在 magpie 上不存在而直接变 ERROR，
 * 而当时下拉框里也只有 deepseek 的模型，用户无路可走。
 */
class ModelOptionSyncTest {

    private static ModelRelayProperties magpieProps() {
        ModelRelayProperties p = new ModelRelayProperties();
        p.setEnabled(true);
        p.setApiKey("magpie-local");
        p.setAnthropicBaseUrl("http://127.0.0.1:3425");
        p.setOpenaiBaseUrl("http://127.0.0.1:3425/v1");
        p.setProviderKey("magpie");
        p.setApiKeyEnv("RELAY_API_KEY");
        p.setModel("workbuddy/deepseek-v4.1-flash");
        p.setModels(List.of("workbuddy/deepseek-v4.1-flash", "workbuddy/hy4flash-free"));
        return p;
    }

    private static AgentRegistry agent(String key, String override) {
        AgentRegistry a = new AgentRegistry();
        a.setId(1L);
        a.setAgentKey(key);
        a.setModelOverride(override);
        return a;
    }

    @Test
    @DisplayName("切到 magpie 后，下拉框模型全部来自新供应商")
    void syncsOptionsFromConfig() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        ModelOptionMapper optionMapper = mock(ModelOptionMapper.class);
        AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
        AgentStatusHistoryMapper historyMapper = mock(AgentStatusHistoryMapper.class);
        when(registryMapper.selectAll()).thenReturn(List.of());

        new ModelOptionSync(relay, optionMapper, registryMapper, historyMapper)
                .run(null);

        // 先全关，避免上一家供应商的模型残留在下拉框里
        verify(optionMapper).disableAll();
        verify(optionMapper).upsertEnabled(eq("magpie"), eq("workbuddy/deepseek-v4.1-flash"), anyString(), anyInt());
        verify(optionMapper).upsertEnabled(eq("magpie"), eq("workbuddy/hy4flash-free"), anyString(), anyInt());
        // 不能再把 deepseek 的模型写进来
        verify(optionMapper, never()).upsertEnabled(eq("deepseek"), anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("失效的 override 被清成 null 并回落全局默认，同时留下状态历史说明原因")
    void clearsStaleOverride() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        ModelOptionMapper optionMapper = mock(ModelOptionMapper.class);
        AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
        AgentStatusHistoryMapper historyMapper = mock(AgentStatusHistoryMapper.class);
        // codex 还指着旧供应商的模型
        when(registryMapper.selectAll()).thenReturn(List.of(agent("codex", "deepseek-v4-pro")));

        new ModelOptionSync(relay, optionMapper, registryMapper, historyMapper).run(null);

        verify(registryMapper).updateModelOverride(eq(1L), isNull());
        verify(registryMapper).updateModel(eq(1L), eq("workbuddy/deepseek-v4.1-flash"));
        ArgumentCaptor<AgentStatusHistory> cap = ArgumentCaptor.forClass(AgentStatusHistory.class);
        verify(historyMapper).insert(cap.capture());
        // 原因必须写清楚，否则用户只看到"模型变成默认了"却不知道为什么
        assertTrue(cap.getValue().getReason().contains("deepseek-v4-pro"), cap.getValue().getReason());
        assertTrue(cap.getValue().getReason().contains("不存在"), cap.getValue().getReason());
    }

    @Test
    @DisplayName("仍然有效的 override 必须原样保留，不能被无差别清掉")
    void keepsValidOverride() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        ModelOptionMapper optionMapper = mock(ModelOptionMapper.class);
        AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
        AgentStatusHistoryMapper historyMapper = mock(AgentStatusHistoryMapper.class);
        when(registryMapper.selectAll()).thenReturn(List.of(agent("opencode", "workbuddy/hy4flash-free")));

        new ModelOptionSync(relay, optionMapper, registryMapper, historyMapper).run(null);

        verify(registryMapper, never()).updateModelOverride(anyLong(), any());
        // MyBatis-Plus 3.5.18 的 BaseMapper 同时有 insert(T) 与 insert(Collection<T>)，
        // 裸 any() 会因重载而歧义编译不过，必须显式指定类型参数
        verify(historyMapper, never()).insert(ArgumentMatchers.<AgentStatusHistory>any());
    }

    @Test
    @DisplayName("中转未启用时不碰模型清单，保留运营手工维护的选项")
    void skipsWhenRelayInactive() {
        ModelRelayProperties p = magpieProps();
        p.setEnabled(false);
        AgentModelRelay relay = new AgentModelRelay(p);
        ModelOptionMapper optionMapper = mock(ModelOptionMapper.class);
        AgentRegistryMapper registryMapper = mock(AgentRegistryMapper.class);
        AgentStatusHistoryMapper historyMapper = mock(AgentStatusHistoryMapper.class);

        new ModelOptionSync(relay, optionMapper, registryMapper, historyMapper).run(null);

        verify(optionMapper, never()).disableAll();
        verify(optionMapper, never()).upsertEnabled(anyString(), anyString(), anyString(), anyInt());
        verify(registryMapper, times(0)).selectAll();
    }

    @Test
    @DisplayName("effectiveOptions 给出与配置一致的顺序，前端下拉顺序稳定")
    void effectiveOptionsFollowConfigOrder() {
        AgentModelRelay relay = new AgentModelRelay(magpieProps());
        ModelOptionSync sync = new ModelOptionSync(
                relay, mock(ModelOptionMapper.class), mock(AgentRegistryMapper.class),
                mock(AgentStatusHistoryMapper.class));
        assertEquals(List.of("workbuddy/deepseek-v4.1-flash", "workbuddy/hy4flash-free"),
                List.copyOf(sync.effectiveOptions().keySet()));
    }
}
