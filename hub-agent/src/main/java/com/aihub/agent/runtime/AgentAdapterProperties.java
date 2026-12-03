package com.aihub.agent.runtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent 适配规格：决定"这个 Agent 怎么走中转、怎么查认证"。
 *
 * <p><b>为什么要有这一层</b>：接入第四个 Agent 时，早期代码里要改三个地方的
 * {@code switch (agentKey)} —— 中转写配置文件的分支、认证探测的分支，
 * 以及文档里的一句"支持三种"。前两处是硬编码，意味着"支持新 Agent"这件事
 * 必须重新编译打包，与"系统必须支持后续扩展新 Agent"的要求直接冲突。
 *
 * <p>真正需要 switch 的不是 Agent 名字，而是它的<b>行为族</b>：
 * <ul>
 *   <li>{@link RelayFlavor}：配置怎么改（环境变量 / TOML / JSON / 不改）</li>
 *   <li>{@link AuthProbe}：认证状态怎么读（JSON 字段 / 关键词 / 无）</li>
 * </ul>
 * 这两族都是有限的、由第三方工具自身决定的。把它们抽成配置项之后，
 * 接入一个行为与现有三者相同的新 Agent 就是加一段 YAML，不用碰 Java。
 *
 * <p>配置里没有声明的 Agent 不会报错：{@link #specOf(String)} 返回"原生模式 + 无认证探测"，
 * 它仍然能用自己的官方账号正常执行任务。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hub.agent-adapters")
public class AgentAdapterProperties {

    /**
     * agentKey → 规格。内置三个在下面 {@link #defaults()} 里给默认值，
     * 配置可以覆盖，也可以追加新的 key。
     */
    private Map<String, Spec> adapters = defaults();

    /** 一个 Agent 的适配规格。 */
    @Data
    public static class Spec {

        /** 中转接法。留空按 {@link RelayFlavor#NONE} 处理，即不动它的配置。 */
        private String flavor = "NONE";

        /**
         * 查认证状态的命令，会以 {@code <executable> <authCommand>} 形式执行。
         *
         * <p>留空表示"这个 Agent 没有官方认证查询入口"。
         * 只能填官方提供的状态查询子命令 —— 不许读凭据文件、不许打印 token。
         */
        private String authCommand = "";

        /** 认证输出的解析方式，见 {@link AuthProbe}。 */
        private String authProbe = "NONE";

        /** 该 Agent 的 ACP 启动命令，留空则用注册表里的 acp_command / acp_adapter_path。 */
        private String acpCommand = "";
    }

    /** 配置里没写时的兜底：三个已知 Agent 维持改造前的行为，不给用户制造意外。 */
    private static Map<String, Spec> defaults() {
        Map<String, Spec> m = new LinkedHashMap<>();
        m.put("claude-code", spec("CLAUDE", "auth status --json", "CLAUDE_JSON", ""));
        m.put("codex", spec("CODEX", "login status", "CODEX_LOGIN", ""));
        m.put("opencode", spec("OPENCODE", "auth list", "OPENCODE_AUTH_LIST", ""));
        return m;
    }

    private static Spec spec(String flavor, String authCommand, String authProbe, String acpCommand) {
        Spec s = new Spec();
        s.setFlavor(flavor);
        s.setAuthCommand(authCommand);
        s.setAuthProbe(authProbe);
        s.setAcpCommand(acpCommand);
        return s;
    }

    /**
     * 取某个 Agent 的规格。未声明时返回"什么都不做"的规格而不是 null ——
     * 调用方不必判空，遗漏配置的后果是"按原生模式跑"，这是安全的默认值。
     */
    public Spec specOf(String agentKey) {
        if (agentKey == null || adapters == null) {
            return new Spec();
        }
        Spec s = adapters.get(agentKey);
        return s == null ? new Spec() : s;
    }

    /** 该 Agent 走哪种中转接法。 */
    public RelayFlavor flavorOf(String agentKey) {
        return RelayFlavor.parse(specOf(agentKey).getFlavor());
    }

    /** 该 Agent 的认证解析方式。 */
    public AuthProbe authProbeOf(String agentKey) {
        return AuthProbe.of(specOf(agentKey).getAuthProbe());
    }
}
