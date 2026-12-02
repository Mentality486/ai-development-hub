package com.aihub.agent.runtime;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatusHistory;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.agent.mapper.AgentStatusHistoryMapper;
import com.aihub.agent.mapper.ModelOptionMapper;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时把"当前供应商支持的模型"同步进 {@code hub_model_option}，并清理失效的 override。
 *
 * <p><b>这个类是被一个真实故障逼出来的</b>：把中转从直连 DeepSeek 换成 magpie 网关后，
 * Codex 立刻变成 ERROR —— 因为库里它的 {@code model_override} 还是 {@code deepseek-v4-pro}，
 * 而 magpie 上没有这个模型 ID（它叫 {@code workbuddy/deepseek-v4.1-flash}）。
 * 结果是：工具能启动、会话能建，但一收到 prompt 就报模型不存在。
 *
 * <p>更麻烦的是当时的模型下拉框也还是 deepseek 的两个模型 —— 用户就算想改，
 * 选项里也没有能用的，等于把人卡死在错误状态里。
 *
 * <p>所以正确的做法不是"手工去数据库改那一行"，而是让系统自己保证：
 * <ol>
 *   <li>模型清单以配置为准（{@code hub.model-relay.models}），启动即落库；</li>
 *   <li>不属于当前供应商的模型一律置为不可选（供应商切回去、重启即恢复）；</li>
 *   <li>任何 Agent 的 override 若不在可用清单里，自动回落"跟随全局默认"并写一条状态历史，
 *       说明为什么被清掉 —— 不让人猜。</li>
 * </ol>
 *
 * <p>顺序很重要：必须排在 Agent 发现之前，否则发现过程会先用旧模型去握手，
 * 白白记录一次 ERROR，页面上一闪而过一个假故障。
 */
@Component
@Order(0)
public class ModelOptionSync implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ModelOptionSync.class);

    /**
     * 已知模型的人类可读名。没登记的模型直接用 ID 当名字 ——
     * 猜错名字比显示 ID 更糟，ID 至少能直接复制去调 API。
     */
    private static final Map<String, String> DISPLAY_NAMES = Map.of(
            "deepseek-flash", "DeepSeek V4.1 Flash",
            "deepseek-v4-pro", "DeepSeek V4 Pro",
            "workbuddy/deepseek-v4.1-flash", "DeepSeek V4.1 Flash (WorkBuddy)",
            "workbuddy/hy4flash-free", "Hy4 Flash (WorkBuddy)",
            "deepseek/deepseek-flash", "DeepSeek V4.1 Flash (直连)",
            "group/never-stuck", "永不卡住（路由组）");

    private final AgentModelRelay modelRelay;
    private final ModelOptionMapper modelOptionMapper;
    private final AgentRegistryMapper registryMapper;
    private final AgentStatusHistoryMapper historyMapper;

    public ModelOptionSync(AgentModelRelay modelRelay,
                           ModelOptionMapper modelOptionMapper,
                           AgentRegistryMapper registryMapper,
                           AgentStatusHistoryMapper historyMapper) {
        this.modelRelay = modelRelay;
        this.modelOptionMapper = modelOptionMapper;
        this.registryMapper = registryMapper;
        this.historyMapper = historyMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            sync();
        } catch (RuntimeException e) {
            // 同步失败不该拖垮启动：最坏情况就是下拉框里少几个可选项
            log.warn("模型清单同步失败（不影响启动）: {}", e.getMessage(), e);
        }
    }

    private void sync() {
        if (!modelRelay.active()) {
            // 中转没开时模型清单是运营自己维护的，不要覆盖人家手工配的东西
            log.info("模型中转未启用，跳过模型清单同步");
            return;
        }
        String provider = modelRelay.providerKey();
        List<String> models = modelRelay.models();

        // 先全部置不可选，再把当前供应商的模型逐个置回可选。
        // 用"先全关"而不是"算出差集逐个关"，是因为后者要拼动态 IN，
        // 而这里的行数是个位数，全关一遍的成本可以忽略。
        modelOptionMapper.disableAll();
        int sort = 10;
        for (String m : models) {
            String name = DISPLAY_NAMES.getOrDefault(m, m);
            modelOptionMapper.upsertEnabled(provider, m, name, sort);
            sort += 10;
        }
        log.info("模型清单已按供应商 [{}] 同步：{}", provider, models);

        // 清理指向不存在模型的 override
        Set<String> available = new LinkedHashSet<>(models);
        // 默认模型本身也必须可用，否则"跟随默认"的 Agent 一样会失败
        if (!available.contains(modelRelay.defaultModel())) {
            log.warn("默认模型 {} 不在供应商 [{}] 的模型清单里，Agent 启动会失败。"
                            + "请检查 RELAY_MODEL 与 RELAY_MODELS 是否一致",
                    modelRelay.defaultModel(), provider);
        }
        for (AgentRegistry a : registryMapper.selectAll()) {
            String ov = a.getModelOverride();
            if (ov == null || ov.isBlank()) {
                continue;
            }
            if (available.contains(ov.trim())) {
                continue;
            }
            registryMapper.updateModelOverride(a.getId(), null);
            String effective = modelRelay.defaultModel();
            registryMapper.updateModel(a.getId(), effective);
            historyMapper.insert(history(a.getId(), ov, effective));
            log.warn("Agent [{}] 的原模型 {} 在供应商 [{}] 下不存在，已回落全局默认 {}",
                    a.getAgentKey(), ov, provider, effective);
        }
    }

    private AgentStatusHistory history(Long agentId, String oldModel, String newModel) {
        AgentStatusHistory h = new AgentStatusHistory();
        h.setAgentId(agentId);
        // 状态本身没变，这里借用历史表记录"配置变更"，from/to 都填当前状态占位
        h.setFromStatus("CONFIG");
        h.setToStatus("CONFIG");
        String reason = "模型 " + oldModel + " 在切换后的供应商下不存在，已回落全局默认 " + newModel;
        h.setReason(reason);
        h.setDetail(reason);
        return h;
    }

    /** 供测试与排查用：当前应当出现在下拉框里的模型，按顺序。 */
    public Map<String, String> effectiveOptions() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String id : modelRelay.models()) {
            m.put(id, DISPLAY_NAMES.getOrDefault(id, id));
        }
        return m;
    }
}
