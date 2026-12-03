package com.aihub.agent.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱命令组装。
 *
 * <p>这些断言看起来琐碎，但每一条都对应一个"开起来就全挂"的具体事故：
 * 少挂 {@code /lib} 会让 bash 起不来、{@code .git} 写不了会让 Agent 自以为提交成功、
 * 命令没加引号会让带空格的路径被拆成两个参数。
 */
class SandboxLauncherTest {

    @TempDir
    Path tmp;

    private SandboxProperties props;
    private SandboxLauncher launcher;
    private Path sandboxHome;
    private String originalHome;
    private String originalUserHome;

    /**
     * 把 AI Hub 根目录和"用户家目录"都指到临时目录，并造出被挂载的那几个子目录。
     *
     * <p><b>为什么必须这样</b>：这些断言验的是挂载清单，而挂载清单取决于
     * {@code ~/projects}、{@code ~/.npm-global} 是否存在（不存在就跳过挂载）。
     * 直接读真实家目录的话，测试结果就变成了"开发机上碰巧有这个目录"
     * —— 在 CI runner 上 {@code /home/runner/projects} 不存在，
     * {@code projectsAreReadOnlySoWorktreeCanSeeHistory} 立刻红，
     * 而代码本身没问题。测试应当构造它需要的环境，而不是假设环境正好合适。
     */
    @BeforeEach
    void setUp() throws IOException {
        originalHome = System.getProperty(com.aihub.common.HubPaths.PROPERTY);
        originalUserHome = System.getProperty("user.home");

        // 假家目录：SandboxLauncher 用它去拼 ~/.npm-global、~/.m2/repository、~/projects
        Path fakeHome = Files.createDirectories(tmp.resolve("fakehome"));
        Files.createDirectories(fakeHome.resolve(".npm-global/bin"));
        Files.createDirectories(fakeHome.resolve(".m2/repository"));
        Files.createDirectories(fakeHome.resolve("projects"));
        System.setProperty("user.home", fakeHome.toString());

        // AI Hub 根目录
        Path hubHome = Files.createDirectories(tmp.resolve("aihub"));
        Files.createDirectories(hubHome.resolve("identity"));
        System.setProperty(com.aihub.common.HubPaths.PROPERTY, hubHome.toString());

        props = new SandboxProperties();
        launcher = new SandboxLauncher(props);
        sandboxHome = Files.createDirectories(tmp.resolve("sandbox-home"));
    }

    @AfterEach
    void tearDown() {
        props.setEnabled(false);
        if (originalHome == null) {
            System.clearProperty(com.aihub.common.HubPaths.PROPERTY);
        } else {
            System.setProperty(com.aihub.common.HubPaths.PROPERTY, originalHome);
        }
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void disabledByDefaultReturnsCommandUntouched() {
        // 默认必须是关的：开错的表现是"Agent 起不来"，而这会打断所有任务。
        // 先让现有链路不受影响，再由人确认后打开。
        assertFalse(new SandboxProperties().isEnabled());
        String cmd = "opencode acp";
        assertEquals(cmd, launcher.wrap(cmd, sandboxHome));
    }

    @Test
    void enabledWrapsWithBwrap() {
        props.setEnabled(true);
        String wrapped = launcher.wrap("opencode acp", sandboxHome);
        assertTrue(wrapped.contains("/usr/bin/bwrap"), "应调用 bwrap: " + wrapped);
        assertTrue(wrapped.endsWith("'opencode acp'"), "原命令应作为最后一个参数: " + wrapped);
    }

    @Test
    void isolatesProcessTree() {
        props.setEnabled(true);
        String wrapped = launcher.wrap("opencode acp", sandboxHome);
        // --die-with-parent：Hub 一死沙箱内进程跟着死，从源头掐掉孤儿 Agent
        // （之前泄漏过 68 个 codex-acp、吃 5.6G）
        assertTrue(wrapped.contains("--die-with-parent"), wrapped);
        assertTrue(wrapped.contains("--unshare-pid"), wrapped);
    }

    @Test
    void identityIsReadOnlyEvenThoughHubHomeIsWritable() {
        props.setEnabled(true);
        String wrapped = launcher.wrap("opencode acp", sandboxHome);
        // 顺序很重要：先 --bind 整个 hub home（可写），再把 identity 盖成只读。
        // 反过来写的话人格文件就是可写的，Agent 能改自己的规则。
        int bind = wrapped.indexOf("--bind");
        int roBindIdentity = wrapped.lastIndexOf("--ro-bind");
        assertTrue(bind >= 0, wrapped);
        assertTrue(roBindIdentity > bind, "identity 的只读挂载必须排在可写挂载之后: " + wrapped);
    }

    @Test
    void projectsAreReadOnlySoWorktreeCanSeeHistory() {
        props.setEnabled(true);
        String wrapped = launcher.wrap("opencode acp", sandboxHome);
        // worktree 的 .git 是指向主仓库的指针文件，主仓库不挂进来时
        // 沙箱内 git status 会报 fatal: not a git repository。
        // 挂成只读：读得到历史、改不了历史，提交由 Hub 在沙箱外做。
        assertTrue(
                wrapped.contains("--ro-bind") && wrapped.contains("/projects"),
                "主仓库应只读挂载: " + wrapped);
    }

    @Test
    void commandWithSpacesIsQuotedAsSingleArgument() {
        props.setEnabled(true);
        String wrapped = launcher.wrap("cd /a b && echo 'x y'", sandboxHome);
        // 不逐个加引号的话，带空格的路径会被拆成多个参数，
        // 表现是"包装成功了但命令被改写"—— 最难查的一类。
        assertTrue(wrapped.contains("'cd /a b && echo '\\''x y'\\'''"), wrapped);
    }

    @Test
    void missingSandboxHomeFallsBackToUnwrapped() {
        props.setEnabled(true);
        // 目录不存在时退回不加沙箱，而不是抛异常让 Agent 起不来。
        // 让 Agent 起不来比让它跑在沙箱外更糟 —— 但 wrap 必须打警告，不能静默。
        String cmd = "opencode acp";
        assertEquals(cmd, launcher.wrap(cmd, tmp.resolve("does-not-exist")));
    }

    @Test
    void blankCommandIsRejectedInsideBuildArgv() {
        props.setEnabled(true);
        assertThrows(IllegalArgumentException.class, () -> launcher.buildArgv("  ", sandboxHome));
    }

    @Test
    void sandboxHomeIsPerAgent() {
        // 池里三个 Agent 是三个独立长驻进程。共用 HOME 等于 claude 的会话历史
        // 躺在 codex 也能读到的地方 —— 注释里说要避免的事，代码得自己做到。
        Path a = launcher.sandboxHome("claude-code");
        Path b = launcher.sandboxHome("codex");
        assertNotNull(a);
        assertNotNull(b);
        assertFalse(a.equals(b), "不同 Agent 必须拿到不同的 HOME");
        assertTrue(a.endsWith("claude-code"), a.toString());
    }

    @Test
    void sandboxHomeNameIsSanitized() {
        // agentKey 来自数据库配置，可能带斜杠或空格。直接拼路径会逃出父目录。
        Path p = launcher.sandboxHome("../../etc/passwd");
        assertNotNull(p);
        Path parent = com.aihub.common.HubPaths.home()
                .resolve("runtime/sandbox-home").toAbsolutePath().normalize();
        // 真正要验的是"没逃出去"，不是"字面上不含两个点"——
        // 清洗后的名字是 `.._.._etc_passwd`，里面确实有 ".." 子串，
        // 但它是一个合法目录名，normalize 之后仍在父目录下。
        Path normalized = p.toAbsolutePath().normalize();
        assertTrue(normalized.startsWith(parent),
                "必须落在固定父目录下: " + normalized + " 父=" + parent);
        assertEquals(parent.resolve(".._.._etc_passwd"), normalized);
    }

    @Test
    void chdirPointsIntoWritableHubHome() {
        props.setEnabled(true);
        List<String> argv = launcher.buildArgv("opencode acp", sandboxHome);
        int i = argv.indexOf("--chdir");
        assertTrue(i >= 0, argv.toString());
        // cwd 必须落在可写挂载内，否则 Agent 一启动就 EACCES
        assertEquals(com.aihub.common.HubPaths.home().toAbsolutePath().normalize().toString(),
                argv.get(i + 1));
    }

    @Test
    void homeEnvPointsAtSandboxHomeNotRealHome() {
        props.setEnabled(true);
        List<String> argv = launcher.buildArgv("opencode acp", sandboxHome);
        int i = argv.indexOf("--setenv");
        assertTrue(i >= 0, argv.toString());
        assertEquals("HOME", argv.get(i + 1));
        assertEquals(sandboxHome.toAbsolutePath().normalize().toString(), argv.get(i + 2));
    }

    @Test
    void pathEnvIncludesNpmGlobalBin() {
        props.setEnabled(true);
        List<String> argv = launcher.buildArgv("opencode acp", sandboxHome);
        int pathIdx = -1;
        for (int i = 0; i + 1 < argv.size(); i++) {
            if ("--setenv".equals(argv.get(i)) && "PATH".equals(argv.get(i + 1))) {
                pathIdx = i + 2;
                break;
            }
        }
        // 这条是实测踩出来的：沙箱里 HOME 换了，bash -l 重新算出来的 PATH 不含
        // 原 HOME 下的 ~/.npm-global/bin，于是 claude/opencode 全部 command not found。
        // 表现很迷惑 —— 沙箱能跑、git 能用，只有 Agent 本体"不见了"。
        assertTrue(pathIdx > 0, "必须显式设置 PATH，否则 Agent 本体找不到: " + argv);
        assertTrue(argv.get(pathIdx).contains(".npm-global/bin"),
                "PATH 里必须含 npm 全局 bin: " + argv.get(pathIdx));
    }

    @Test
    void propertiesBindFromConfigKeys() {
        // 验的是"配置键名与字段的映射关系"。拼错一个字母（比如 enabled 写成 enable）
        // 时程序照常启动、开关静默失效，而"沙箱没生效"在外观上完全看不出来。
        // 用 Binder 而不是 @SpringBootTest：这里不需要数据库，起整个容器不值得。
        var mapper = new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(
                java.util.Map.of("hub.agent.sandbox.enabled", "true",
                        "hub.agent.sandbox.bwrap", "/opt/bwrap"));
        var binder = new org.springframework.boot.context.properties.bind.Binder(
                java.util.List.of(mapper));
        SandboxProperties p = binder.bind("hub.agent.sandbox",
                org.springframework.boot.context.properties.bind.Bindable.of(SandboxProperties.class)).get();
        assertTrue(p.isEnabled(), "sandbox.enabled 没绑上");
        assertEquals("/opt/bwrap", p.getBwrap(), "sandbox.bwrap 没绑上");
    }
}
