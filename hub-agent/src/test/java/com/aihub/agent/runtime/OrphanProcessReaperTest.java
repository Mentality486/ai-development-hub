package com.aihub.agent.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aihub.agent.runtime.OrphanProcessReaper.Proc;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 孤儿回收的判据测试。
 *
 * <p>这段逻辑会真的杀进程，杀错了就是杀掉用户正在用的编辑器，所以每条边界都要用假数据钉死，
 * 不能只靠"跑一次看着没事"。
 */
class OrphanProcessReaperTest {

    private static final List<String> MARKERS = List.of("claude-agent-acp", "codex-acp", "opencode");
    private static final long SELF = 9000;

    private static Proc p(long pid, long ppid, String args) {
        return new Proc(pid, ppid, args);
    }

    @Test
    @DisplayName("祖先链追不到自己的 agent 进程算孤儿")
    void unrelatedAgentIsOrphan() {
        // 100 挂在 50 下面，50 挂在 1 下面，跟我们无关 —— 这是上一轮遗留的
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(50, 1, "bash"),
                p(100, 50, "/usr/bin/node /home/u/.npm-global/bin/codex-acp"),
                p(SELF, 50, "java -jar hub-server.jar"));
        assertEquals(List.of(100L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }

    @Test
    @DisplayName("WSL 下被 subreaper 收走的孤儿也要认出来（ppid 不是 1）")
    void subreaperOrphanIsCaught() {
        // 实测 WSL 的孤儿会被某个会话 bash 收走，ppid 是那个 bash 而不是 1。
        // 这条用例就是钉住"只看 ppid==1 会漏"这个坑。
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(55199, 1, "bash"),
                p(30446, 55199, "codex-acp 300"),
                p(SELF, 1, "java -jar hub-server.jar"));
        assertEquals(List.of(30446L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }

    @Test
    @DisplayName("自己这条进程树上的一个都不碰")
    void descendantsOfSelfAreUntouched() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(SELF, 1, "java -jar hub-server.jar"),
                p(9100, SELF, "codex-acp"),          // 我们的直接子进程
                p(9200, 9100, "codex-acp worker"));  // 孙进程
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("自己的祖先进程也不碰")
    void ancestorsOfSelfAreUntouched() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(8000, 1, "systemd --user"),
                p(SELF, 8000, "java -jar hub-server.jar"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("不是 agent 的进程不碰")
    void unrelatedProcessesIgnored() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(200, 1, "/usr/bin/vim notes.md"),
                p(201, 1, "tmux: server"),
                p(202, 1, "/usr/bin/python3 train.py"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("hub-server 自身绝不杀")
    void neverKillsHubServer() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(300, 1, "java -jar hub-server/target/hub-server-0.1.0-SNAPSHOT.jar"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("ps 里出现另一个 hub-server 也不杀（可能是运维另起的一个）")
    void otherHubServerIsIgnored() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(301, 1, "java -jar hub-server.jar --spring.profiles.active=dev"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("pid 1 自身不能被杀")
    void pidOneSkipped() {
        List<Proc> all = List.of(p(1, 0, "/init opencode"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, MARKERS).isEmpty());
    }

    @Test
    @DisplayName("opencode 这种不带 acp 后缀的命令也能认出来")
    void matchesPlainOpencode() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(500, 1, "/usr/bin/node /home/u/.npm-global/bin/opencode acp"));
        assertEquals(List.of(500L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }

    @Test
    @DisplayName("特征表为空时一个都不杀")
    void emptyMarkersKillNothing() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(100, 1, "codex-acp"));
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, List.of()).isEmpty());
        assertTrue(OrphanProcessReaper.pickOrphans(all, SELF, null).isEmpty());
    }

    @Test
    @DisplayName("畸形行不炸")
    void malformedLinesAreSafe() {
        assertNull(OrphanProcessReaper.parse(null));
        assertNull(OrphanProcessReaper.parse(""));
        assertNull(OrphanProcessReaper.parse("   "));
        assertNull(OrphanProcessReaper.parse("100"));
        assertNull(OrphanProcessReaper.parse("abc def ghi"));
        assertEquals(new Proc(100, 1, "codex-acp"), OrphanProcessReaper.parse("  100    1 codex-acp"));
    }

    @Test
    @DisplayName("args 里有空格也能完整取到")
    void argsWithSpacesParsed() {
        Proc p = OrphanProcessReaper.parse("100 1 /usr/bin/node /path/to/codex-acp --flag a");
        assertEquals("/usr/bin/node /path/to/codex-acp --flag a", p.args());
    }

    @Test
    @DisplayName("默认特征表覆盖三种首批 Agent")
    void defaultMarkersCoverFirstBatch() {
        assertTrue(OrphanProcessReaper.DEFAULT_MARKERS.stream().anyMatch(m -> m.contains("claude")));
        assertTrue(OrphanProcessReaper.DEFAULT_MARKERS.stream().anyMatch(m -> m.contains("codex")));
        assertTrue(OrphanProcessReaper.DEFAULT_MARKERS.stream().anyMatch(m -> m.contains("opencode")));
    }

    @Test
    @DisplayName("排除表必须含 hub-server 自身")
    void neverListProtectsSelf() {
        assertTrue(OrphanProcessReaper.NEVER.stream().anyMatch(n -> n.contains("hub-server")));
        assertFalse(OrphanProcessReaper.NEVER.isEmpty());
    }

    @Test
    @DisplayName("父子链断裂（父 pid 不在表里）时按不可达处理，可以杀")
    void brokenChainIsTreatedAsUnrelated() {
        // 表里只有 100，它的 ppid=777 不在表里 —— 说明那个父进程已经没了
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(100, 777, "codex-acp"),
                p(SELF, 1, "java -jar hub-server.jar"));
        assertEquals(List.of(100L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }

    @Test
    @DisplayName("祖先进程链里有环也不会死循环")
    void cycleInAncestryIsSafe() {
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(60, 61, "bash"),
                p(61, 60, "bash"),
                p(100, 60, "codex-acp"),
                p(SELF, 1, "java -jar hub-server.jar"));
        // 环追不到 SELF，所以环里那两个含 agent 关键字的会被判成孤儿；关键是函数要能返回而不是转圈。
        // 60/61 的命令行是 "bash"，不含任何 agent 特征，所以实际只剩 100 该杀。
        assertEquals(List.of(100L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }

    @Test
    @DisplayName("共同的祖先 init / 登录 bash 不能被当成'有关系'")
    void sharedAncestorsDoNotShieldEverything() {
        // 这是第一版实现的真实缺陷：把整条祖先链当保护名单，而 init 是所有进程的祖先，
        // 于是每个孤儿都被判成"和我有关系"，一个都清不掉，回收等于没做。
        List<Proc> all = List.of(
                p(1, 0, "/sbin/init"),
                p(55199, 1, "bash"),
                p(30446, 55199, "codex-acp 300"),
                p(SELF, 55199, "java -jar hub-server.jar"));
        assertEquals(List.of(30446L), OrphanProcessReaper.pickOrphans(all, SELF, MARKERS));
    }
}
