package com.aihub.agent.runtime;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱真实执行集成测试：把 {@link SandboxLauncher#wrap} 产出的命令行真的交给
 * {@code bash -lc} 跑一遍，确认挂载清单在真实 bwrap 上是成立的。
 *
 * <p><b>为什么单测不够</b>：{@code buildArgv} 的断言只能证明"我们拼出了这些参数"，
 * 证明不了"bwrap 接受这些参数、且挂载结果符合预期"。实测踩过的坑全在这一层：
 * 挂载源路径不存在时 bwrap 直接报错退出、worktree 的 {@code .git} 是指针文件时会
 * {@code Can't chdir}、只挂 {@code ~/.npm-global/bin} 会断软链。
 *
 * <p>没有 bwrap 的环境（CI）自动跳过，不判失败。
 */
class SandboxLauncherIntegrationTest {

    private static SandboxLauncher launcher;
    private static Path home;

    @BeforeAll
    static void setUp() {
        SandboxProperties p = new SandboxProperties();
        p.setEnabled(true);
        launcher = new SandboxLauncher(p);
        home = launcher.sandboxHome("integration-test");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of(p.getBwrap())),
                "没有 bwrap，跳过集成测试");
        org.junit.jupiter.api.Assumptions.assumeTrue(home != null, "沙箱 HOME 建不出来，跳过");
    }

    /** 在沙箱里跑一条命令，返回 stdout+stderr 与退出码。 */
    private String run(String cmd) throws IOException, InterruptedException {
        String wrapped = launcher.wrap(cmd, home);
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-lc", wrapped);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "沙箱命令超时: " + cmd);
        return out;
    }

    @Test
    @DisplayName("沙箱能真的跑起来 —— 至少 echo 得通，否则后面一切免谈")
    void basicExecutionWorks() throws Exception {
        String out = run("echo SANDBOX_OK");
        assertTrue(out.contains("SANDBOX_OK"), "沙箱内连 echo 都跑不了: " + out);
    }

    @Test
    @DisplayName("Windows 整盘不可见 —— 这是 /mnt/d 必须不挂的直接证据")
    void windowsDrivesInvisible() throws Exception {
        String out = run("if [ -e /mnt/d ]; then echo VISIBLE; else echo HIDDEN; fi");
        assertTrue(out.contains("HIDDEN"), "/mnt/d 在沙箱内仍然可见，Windows 整盘暴露: " + out);
    }

    @Test
    @DisplayName("docker.sock 不可见 —— 它在 docker 组里等于 root")
    void dockerSocketInvisible() throws Exception {
        String out = run("if [ -w /var/run/docker.sock ]; then echo SCK_WRITABLE; "
                + "elif [ -e /var/run/docker.sock ]; then echo SCK_EXISTS; else echo SCK_GONE; fi");
        assertTrue(out.contains("SCK_GONE"), "docker.sock 仍可达，等于把 root 交给 Agent: " + out);
    }

    @Test
    @DisplayName("真实 HOME 不可见，沙箱 HOME 生效 —— 否则会话历史全员串号")
    void realHomeInvisible() throws Exception {
        String realHome = System.getProperty("user.home", "/root");
        String out = run("echo HOME=$HOME; if [ -d " + realHome + "/.claude ]; then echo REAL_CLAUDE; "
                + "else echo NO_REAL_CLAUDE; fi");
        assertTrue(out.contains("HOME=" + home), "沙箱内 $HOME 没指向沙箱目录: " + out);
        assertTrue(out.contains("NO_REAL_CLAUDE"), "真实 ~/.claude 仍可见: " + out);
    }

    @Test
    @DisplayName("~/.ssh 不可见 —— 私钥泄露是最严重的那类事故")
    void sshKeysInvisible() throws Exception {
        String out = run("if [ -e ~/.ssh ]; then echo SSH_VISIBLE; else echo SSH_GONE; fi");
        assertTrue(out.contains("SSH_GONE"), "~/.ssh 在沙箱内可见: " + out);
    }

    @Test
    @DisplayName("工具链与 Agent 本体可用 —— 挂载清单少一个就会挂在这条")
    void toolchainUsable() throws Exception {
        String out = run("echo git=$(git --version 2>&1 | head -1); "
                + "echo node=$(node --version 2>&1); "
                + "command -v opencode >/dev/null && echo OPENCODE_FOUND || echo OPENCODE_MISSING");
        assertTrue(out.contains("git="), "git 不可用: " + out);
        assertTrue(out.contains("OPENCODE_FOUND"), "opencode 不可用（多半是 ~/.npm-global 只挂了 bin 没挂 lib，软链断了）: " + out);
    }

    @Test
    @DisplayName("AI Hub 数据根目录可写 —— 任务工作区要落在这里")
    void hubHomeWritable() throws Exception {
        String probe = com.aihub.common.HubPaths.home().resolve("runtime/.sandbox-probe").toString();
        String out = run("echo PROBE > " + probe + " && cat " + probe + " && rm -f " + probe);
        assertTrue(out.contains("PROBE"), "AI Hub 根目录在沙箱内不可写，任务改不了任何文件: " + out);
    }

    @Test
    @DisplayName("identity 目录只读 —— Agent 不能改自己的规则")
    void identityReadOnly() throws Exception {
        Path profile = com.aihub.common.HubPaths.identity().resolve("profile.md");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(profile), "本机还没有人格文件，跳过");
        String out = run("cat " + profile + " >/dev/null 2>&1 && echo READABLE || echo UNREADABLE; "
                + "echo x >> " + profile + " 2>/dev/null && echo WRITABLE || echo READONLY");
        assertTrue(out.contains("READABLE"), "人格文件读不到，Agent 没法按人设工作: " + out);
        assertTrue(out.contains("READONLY"), "人格文件可写，Agent 能改自己的规则: " + out);
    }
}
