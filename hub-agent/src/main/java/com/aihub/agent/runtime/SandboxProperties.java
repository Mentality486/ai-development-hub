package com.aihub.agent.runtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Agent 沙箱配置。对应 application.yml 的 {@code hub.agent.sandbox.*}。
 *
 * <p><b>为什么默认关</b>：沙箱一旦开错，表现是"Agent 起不来"或"能起但写不了文件"，
 * 而这会打断所有任务。所以它必须能一键关回去；默认值取安全的那一侧 ——
 * 先让现有链路不受影响，再由人手开。
 */
@Data
@Component
@ConfigurationProperties(prefix = "hub.agent.sandbox")
public class SandboxProperties {

    /** 总开关。关掉时 {@link SandboxLauncher#wrap} 原样返回命令。 */
    private boolean enabled = false;

    /**
     * bubblewrap 可执行文件。路径可配是因为不同发行版装的位置不一致
     * （Ubuntu 在 /usr/bin/bubblewrap，也有打包成 /usr/bin/bwrap 的）。
     * 默认取 Ubuntu 的 /usr/bin/bwrap —— 本项目只支持 WSL Ubuntu Native。
     */
    private String bwrap = "/usr/bin/bwrap";
}
