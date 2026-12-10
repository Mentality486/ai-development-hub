package com.aihub.agent.runtime;

import com.aihub.agent.acp.AcpClient;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Agent 进程池：一个 Agent 一个长驻 ACP 子进程，多个会话复用它。
 *
 * <p>为什么不每次执行都起新进程：实测 OpenCode 冷启动到 ACP 握手完成约 1–2 秒，
 * 每次任务都重启纯属浪费；而且 ACP 协议本身就支持在同一进程上开多个 session
 * （sessionId 区分），事件推送也带 sessionId 可以精确路由。
 *
 * <p>生命周期：池里的进程随 Hub 关闭而关闭；空闲超时不在本阶段做（第四阶段随任务调度一起做）。
 */
@Component
public class AgentProcessPool {

    private static final Logger log = LoggerFactory.getLogger(AgentProcessPool.class);

    private final AgentRegistryMapper registryMapper;

    /** 模型中转：给子进程注入 DeepSeek 环境变量，让 Agent 不必登录官方账号。 */
    private final AgentModelRelay modelRelay;

    /** 沙箱：把 Agent 子进程关进 mount namespace，默认可由配置关掉。 */
    private final SandboxLauncher sandbox;

    /** agentKey -> 常驻进程 */
    private final Map<String, Pooled> pool = new ConcurrentHashMap<>();

    /** acpSessionId -> 该会话的事件消费者 */
    private final Map<String, BiConsumer<String, JsonNode>> sessionListeners = new ConcurrentHashMap<>();

    public AgentProcessPool(AgentRegistryMapper registryMapper, AgentModelRelay modelRelay,
                            SandboxLauncher sandbox) {
        this.registryMapper = registryMapper;
        this.modelRelay = modelRelay;
        this.sandbox = sandbox;
    }

    /** 拿到（必要时拉起）某个 Agent 的常驻 ACP 进程。 */
    public Pooled acquire(String agentKey) {
        return pool.computeIfAbsent(agentKey, key -> {
            AgentRegistry agent = registryMapper.selectByKey(key);
            if (agent == null) {
                throw new BusinessException(ErrorCode.AGENT_NOT_FOUND);
            }
            String command = agent.getAcpCommand() != null && !agent.getAcpCommand().isBlank()
                    ? agent.getAcpCommand() : agent.getExecutablePath();
            if (command == null || command.isBlank()) {
                throw new BusinessException(ErrorCode.AGENT_OFFLINE, "该 Agent 未配置可执行命令");
            }
            // 中转配置：三个 Agent 各自需要不同的环境变量/配置文件，由 AgentModelRelay 按 key 分派。
            // 未配置 key 时返回空 Map，Agent 按原生认证方式运行。
            // 模型按 Agent 传入自己的 override：这是"每个 Agent 能单独换模型"的落点。
            // 曾经这里只传 agentKey、模型取自全局常量，导致改模型对已缓存的进程完全不生效。
            AgentModelRelay.Applied relay = modelRelay.prepare(key, agent.getModelOverride());
            // 沙箱包装：开关关着时 wrap 原样返回命令，与改造前完全一致。
            // 注意池里每个 Agent 只有一个长驻进程、要服务多个工作区，所以沙箱不能按任务目录挂，
            // 只能挂 Hub 的数据根目录 —— 所有工作区都在它下面。
            String effective = command;
            if (sandbox != null) {
                Path home = sandbox.sandboxHome(key);
                if (home != null) {
                    effective = sandbox.wrap(command, home);
                }
            }
            AcpClient client = new AcpClient(command, effective, relay.env(), 120_000);
            try {
                client.start();
                JsonNode init = client.initialize();
                log.info("Agent 进程已就绪: {} protocolVersion={} 模型={}", agentKey,
                        init.path("protocolVersion").asInt(),
                        relay.relayed() ? relay.model():"原生认证");
            } catch (IOException e) {
                client.close();
                throw new BusinessException(ErrorCode.AGENT_OFFLINE, "拉起 Agent 失败: " + e.getMessage());
            } catch (RuntimeException e) {
                client.close();
                throw new BusinessException(ErrorCode.AGENT_OFFLINE, "ACP 握手失败: " + e.getMessage());
            }
            Pooled pooled = new Pooled(agent, client);
            // 进程级路由：session/update 按 sessionId 分发给对应会话
            client.onUpdate((acpSessionId, update) -> {
                BiConsumer<String, JsonNode> l = sessionListeners.get(acpSessionId);
                if (l != null) {
                    l.accept(acpSessionId, update);
                }
            });
            return pooled;
        });
    }

    public void subscribe(String acpSessionId, BiConsumer<String, JsonNode> listener) {
        sessionListeners.put(acpSessionId, listener);
    }

    public void unsubscribe(String acpSessionId) {
        if (acpSessionId != null) {
            sessionListeners.remove(acpSessionId);
        }
    }

    /** 设置该 Agent 进程的反向请求处理器（fs 读写、权限申请）。 */
    public void onRequest(String agentKey, BiConsumer<JsonNode, JsonNode> handler) {
        pool.computeIfPresent(agentKey, (k, v) -> {
            v.client().onRequest(handler);
            return v;
        });
    }

    /** 某 Agent 是否已有常驻进程。 */
    public boolean isRunning(String agentKey) {
        Pooled p = pool.get(agentKey);
        return p != null && p.client().isAlive();
    }

    public int runningProcessCount() {
        return (int) pool.values().stream().filter(p -> p.client().isAlive()).count();
    }

    /**
     * 当前真正活着的常驻进程对应的 agentKey。
     *
     * <p>给空闲回收器用：它需要知道"现在有哪些进程占着资源"，再逐个判断还有没有
     * 理由留着。返回的是快照，调用方遍历期间池可能变化，所以遍历里必须容忍
     * {@link #evict} 找不到进程（那说明别人已经关过了）。
     */
    public java.util.Set<String> runningAgentKeys() {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        pool.forEach((key, p) -> {
            if (p.client().isAlive()) {
                keys.add(key);
            }
        });
        return keys;
    }

    /** 关闭某 Agent 的进程（取消全部会话、释放子进程）。 */
    public void evict(String agentKey) {
        Pooled p = pool.remove(agentKey);
        if (p != null) {
            p.client().close();
            log.info("Agent 进程已关闭: {}", agentKey);
        }
    }

    /** Hub 关闭时统一清理，避免留下孤儿进程。 */
    public void evictAll() {
        pool.keySet().forEach(this::evict);
        sessionListeners.clear();
    }

    /** 池中的一个进程。 */
    public record Pooled(AgentRegistry agent, AcpClient client) {
    }
}
