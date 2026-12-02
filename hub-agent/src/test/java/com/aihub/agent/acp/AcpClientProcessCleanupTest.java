package com.aihub.agent.acp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AcpClient#close()} 必须把<b>后代进程</b>一起杀掉。
 *
 * <p>为什么必须用真进程测：这个缺陷的本质是"bash 死了、它的子进程还活着"。
 * 用 mock 无论怎么断言都测不出来。
 *
 * <p>真实代价：修复前实测在 WSL 里积累过 <b>68 个</b>残留 {@code codex-acp} 进程，
 * 每个几十 MB，一路把内存吃光。所以这不是洁癖，是必须钉住的回归点。
 *
 * <p>测法说明：脚本里 {@code sleep 600 &} 后再 {@code wait}，是为了让 bash
 * <b>保持存活</b>——这正是真实场景（{@code bash -lc "opencode acp"} 会一直等着 Agent）。
 * 如果让 bash 立刻退出，测的就不是我们关心的那条路径了。
 */
class AcpClientProcessCleanupTest {

    @TempDir
    Path tmp;

    /** 造一个"bash 存活 + 有一个后台子进程"的脚本，和真实 Agent 的进程结构一致。 */
    private String scriptWithChild(String name) throws Exception {
        Path pid = tmp.resolve(name + ".pid");
        Path sh = tmp.resolve(name + ".sh");
        Files.writeString(sh, "#!/bin/bash\n"
                + "sleep 600 &\n"
                + "echo $! > " + pid.toAbsolutePath() + "\n"
                + "wait\n", StandardCharsets.UTF_8);
        return "bash " + sh.toAbsolutePath();
    }

    /**
     * 带应答的脚本：<b>先读一行请求，再吐响应</b>。
     *
     * <p>不能在启动时就抢着输出——那时客户端还没把这次请求放进 pending，
     * 响应会被当成无人认领的消息丢掉，然后调用方等到超时。
     * 这个坑本身就很值得记下来：真实的 ACP Agent 也是请求驱动应答的。
     *
     * <p>还有一处必须照做：<b>应答里的 id 要原样回带请求里的 id</b>。
     * 客户端的 id 从 1 开始递增，写死成 0 的话响应会被丢进"无人认领"分支，
     * 调用方照样等到超时——测试失败信息看起来像"协议慢"，实际是 id 对不上。
     */
    private String echoingScriptWithChild(String name) throws Exception {
        Path pid = tmp.resolve(name + ".pid");
        Path sh = tmp.resolve(name + ".sh");
        Files.writeString(sh, "#!/bin/bash\n"
                + "sleep 600 &\n"
                + "echo $! > " + pid.toAbsolutePath() + "\n"
                + "read -r line\n"
                + "id=$(printf '%s' \"$line\" | sed -n 's/.*\"id\"[[:space:]]*:[[:space:]]*\\([-0-9]*\\).*/\\1/p')\n"
                + "printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":1}}\\n' \"${id:-0}\"\n"
                + "wait\n", StandardCharsets.UTF_8);
        return "bash " + sh.toAbsolutePath();
    }

    private Path pidFile(String name) {
        return tmp.resolve(name + ".pid");
    }

    private static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private long readPid(Path pidFile) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (Files.exists(pidFile)) {
                String s = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
                if (!s.isEmpty()) {
                    return Long.parseLong(s);
                }
            }
            Thread.sleep(25);
        }
        throw new IllegalStateException("子进程没有写出 pid，测试环境异常");
    }

    private void awaitDeath(long pid, String message) throws Exception {
        for (int i = 0; i < 100 && alive(pid); i++) {
            Thread.sleep(50);
        }
        assertFalse(alive(pid), message + "（pid=" + pid + "）");
    }

    @Test
    @Timeout(90)
    @DisplayName("close() 之后 bash 的后台子进程也必须退出 —— 否则会攒出一堆僵尸 Agent")
    void closeKillsDescendantsNotJustBash() throws Exception {
        long childPid;
        AcpClient client = new AcpClient(scriptWithChild("basic"), null, 8000);
        try {
            client.start();
            childPid = readPid(pidFile("basic"));
            assertTrue(alive(childPid), "子进程应该先真的跑起来，否则这个测试没有意义");
        } finally {
            client.close();
        }
        awaitDeath(childPid, "close() 之后子进程仍然活着 —— 后代没有被杀掉");
    }

    @Test
    @Timeout(90)
    @DisplayName("子孙进程（多层）也要一起收掉，不能只杀一层")
    void closeKillsGrandchildrenToo() throws Exception {
        Path pid = tmp.resolve("deep.pid");
        Path sh = tmp.resolve("deep.sh");
        Files.writeString(sh, "#!/bin/bash\n"
                + "bash -c 'sleep 600 & echo $! > " + pid.toAbsolutePath() + "; wait' &\n"
                + "wait\n", StandardCharsets.UTF_8);

        AcpClient client = new AcpClient("bash " + sh.toAbsolutePath(), null, 8000);
        long grandchildPid;
        try {
            client.start();
            grandchildPid = readPid(pid);
            assertTrue(alive(grandchildPid), "孙进程应该先真的跑起来");
        } finally {
            client.close();
        }
        awaitDeath(grandchildPid, "孙进程仍然活着 —— 只杀了一层");
    }

    @Test
    @Timeout(90)
    @DisplayName("正常握手后关闭，也不留尾巴")
    void closeAfterNormalUseLeavesNothingBehind() throws Exception {
        long childPid;
        AcpClient client = new AcpClient(echoingScriptWithChild("handshake"), null, 8000);
        try {
            client.start();
            childPid = readPid(pidFile("handshake"));
            var res = client.initialize();
            assertEquals(1, res.path("protocolVersion").asInt());
        } finally {
            client.close();
        }
        awaitDeath(childPid, "正常用完关闭后子进程仍然活着");
    }

    @Test
    @Timeout(90)
    @DisplayName("重复 close() 不抛异常，且仍然清理干净")
    void closeIsIdempotent() throws Exception {
        long childPid;
        AcpClient client = new AcpClient(scriptWithChild("twice"), null, 8000);
        client.start();
        childPid = readPid(pidFile("twice"));

        client.close();
        client.close();
        client.close();

        awaitDeath(childPid, "多次 close 之后子进程仍在");
    }

    @Test
    @Timeout(90)
    @DisplayName("进程已经自己退出时，close() 不能卡住")
    void closeOnAlreadyDeadProcessReturnsQuickly() throws Exception {
        AcpClient client = new AcpClient("exit 0", null, 8000);
        client.start();
        for (int i = 0; i < 100 && client.isAlive(); i++) {
            Thread.sleep(20);
        }

        long start = System.currentTimeMillis();
        client.close();
        long cost = System.currentTimeMillis() - start;

        assertTrue(cost < 5000, "进程已死时 close() 不该等超时，实际耗时 " + cost + "ms");
    }

    @Test
    @Timeout(90)
    @DisplayName("没 start 就 close() 也安全")
    void closeWithoutStartIsSafe() {
        AcpClient client = new AcpClient("true", null, 8000);
        client.close();
        client.close();
    }
}
