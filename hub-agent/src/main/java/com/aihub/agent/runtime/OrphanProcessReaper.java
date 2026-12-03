package com.aihub.agent.runtime;

import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.mapper.AgentRegistryMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.springframework.stereotype.Component;

/**
 * 启动时回收上一轮遗留的 Agent 子进程。
 *
 * <p>为什么必须做：{@code AcpClient} 用 {@code /bin/bash -lc} 拉起 Agent，真正的 Agent 是
 * bash 的孙进程。Hub 被 {@code kill -9}、断电、或 WSL 直接关掉时，bash 死了但 node 进程活了下来，
 * 继续占着内存。实测泄漏过 68 个 codex-acp、吃掉 5.6GB，之后每次 ACP 握手都因机器吃满而超时，
 * 看起来像"Agent 挂了"，实际是历史进程堆的。
 *
 * <p>判据是「祖先链里有没有当前 JVM」，不是「父进程是不是 1」：WSL 下孤儿不一定被 PID 1 收走，
 * 实测会被会话的 subreaper 接管，ppid 是那个 bash 而不是 1，只看 ppid==1 会漏掉它们。
 * 反过来，只要一个 Agent 进程往上追不到我们自己，它就一定不是这次跑起来的 ——
 * 回收跑在 {@code @Order(-1)}，此刻我们还没拉起任何 Agent 子进程，这个判据在那个时刻是精确的。
 */
@Component
public class OrphanProcessReaper {

    private static final Logger log = Logger.getLogger(OrphanProcessReaper.class.getName());

    /** 已知的 Agent 进程特征。从注册表拿不到时用这份兜底。 */
    static final List<String> DEFAULT_MARKERS = List.of("claude-agent-acp", "codex-acp", "opencode");

    /**
     * 明确的排除项。
     *
     * <p>必须排除自己：hub-server 的 jar 名里也含 "agent" 字样，误杀就是自杀。
     */
    static final List<String> NEVER = List.of("hub-server", "java -jar", "OrphanProcessReaper");

    private final AgentRegistryMapper registryMapper;

    public OrphanProcessReaper(AgentRegistryMapper registryMapper) {
        this.registryMapper = registryMapper;
    }

    /** 回收结果，便于写日志与自检页展示。 */
    public record Result(List<Long> killed, List<String> details, int scanned) {
    }

    /** ps 的一行。 */
    record Proc(long pid, long ppid, String args) {
    }

    /** 执行一次回收。任何异常都吞掉 —— 清理失败不能妨碍系统启动。 */
    public Result reap() {
        try {
            List<Proc> all = ps();
            long self = ProcessHandle.current().pid();
            List<Long> pids = pickOrphans(all, self, markers());
            List<Proc> byPid = new ArrayList<>();
            for (Proc p : all) {
                if (pids.contains(p.pid())) {
                    byPid.add(p);
                }
            }
            List<String> details = new ArrayList<>();
            for (Proc p : byPid) {
                if (!kill(p.pid())) {
                    log.warning("回收孤儿进程失败（可能已自行退出）：" + p.pid() + " " + p.args());
                    continue;
                }
                details.add(p.pid() + " " + p.args());
                log.warning("已回收上次遗留的 Agent 进程：" + p.pid() + " " + p.args());
            }
            if (!details.isEmpty()) {
                log.warning("启动回收：扫描 " + all.size() + " 个进程，清掉 " + details.size() + " 个孤儿");
            }
            return new Result(pids, details, all.size());
        } catch (Exception e) {
            log.warning("回收孤儿进程失败，已跳过：" + e);
            return new Result(List.of(), List.of(), 0);
        }
    }

    /**
     * 从进程表里挑出该杀的。
     *
     * <p>纯函数，便于用假数据钉住判据 —— 这段逻辑杀错了就是杀掉用户在用的编辑器。
     *
     * <p>两个方向都要排除：
     * <ul>
     *   <li>自己的<b>所有后代</b>（正在用的，杀了就是生产事故）</li>
     *   <li>自己的<b>祖先</b>（杀了就是自杀）</li>
     * </ul>
     * 注意不能简单地把"自己的整条祖先链"当作保护名单：那条链里必然含 init 和登录 bash，
     * 而所有孤儿也都挂在这两个下面，于是所有进程都会被判成"有关系"，一个都清不掉。
     *
     * @param all      整张进程表
     * @param selfPid  当前 JVM 的 pid
     * @param markers  命令行特征
     */
    static List<Long> pickOrphans(List<Proc> all, long selfPid, List<String> markers) {
        List<Long> out = new ArrayList<>();
        if (markers == null || markers.isEmpty()) {
            // 没有特征可依据时宁可什么都不做 —— 全杀是灾难，漏杀只是少清理一次
            return out;
        }
        Map<Long, Long> parentOf = new LinkedHashMap<>();
        for (Proc p : all) {
            parentOf.put(p.pid(), p.ppid());
        }
        Set<Long> ownDescendants = descendantsOf(selfPid, all);
        Set<Long> ownAncestors = ancestorsOf(selfPid, parentOf);

        Set<Long> seen = new LinkedHashSet<>();
        for (Proc p : all) {
            if (p.pid() <= 1 || !seen.add(p.pid())) {
                continue;
            }
            if (!matchesAgent(p.args(), markers) || isNever(p.args())) {
                continue;
            }
            if (ownDescendants.contains(p.pid()) || ownAncestors.contains(p.pid())) {
                continue;
            }
            out.add(p.pid());
        }
        return out;
    }

    /** 自己的所有后代（含孙进程）。 */
    private static Set<Long> descendantsOf(long selfPid, List<Proc> all) {
        Set<Long> out = new LinkedHashSet<>();
        out.add(selfPid);
        boolean grew = true;
        int guard = 0;
        // 反复扫到不再增长为止：进程表的顺序不保证父在前，一遍扫不全
        while (grew && guard++ < 32) {
            grew = false;
            for (Proc p : all) {
                if (out.contains(p.ppid()) && out.add(p.pid())) {
                    grew = true;
                }
            }
        }
        return out;
    }

    /** 自己的祖先（不含自己）。 */
    private static Set<Long> ancestorsOf(long selfPid, Map<Long, Long> parentOf) {
        Set<Long> out = new LinkedHashSet<>();
        Long cur = parentOf.get(selfPid);
        int guard = 0;
        while (cur != null && cur > 0 && guard++ < 64) {
            if (!out.add(cur)) {
                break;
            }
            cur = parentOf.get(cur);
        }
        return out;
    }

    private static boolean matchesAgent(String args, List<String> markers) {
        for (String m : markers) {
            if (m != null && !m.isBlank() && args.contains(m)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNever(String args) {
        for (String n : NEVER) {
            if (args.contains(n)) {
                return true;
            }
        }
        return false;
    }

    /** 特征串：注册表里的可执行文件与 ACP 适配器都算，外加兜底清单。 */
    List<String> markers() {
        Set<String> set = new LinkedHashSet<>(DEFAULT_MARKERS);
        try {
            List<AgentRegistry> agents = registryMapper.selectAll();
            if (agents != null) {
                for (AgentRegistry a : agents) {
                    addMarker(set, a.getExecutablePath());
                    addMarker(set, a.getAcpCommand());
                    addMarker(set, a.getAcpAdapterPath());
                }
            }
        } catch (RuntimeException e) {
            log.fine("读取 Agent 注册表失败，仅用兜底特征：" + e.getMessage());
        }
        return new ArrayList<>(set);
    }

    private static void addMarker(Set<String> set, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        String base = path.substring(path.lastIndexOf('/') + 1).trim();
        // 太短的名字（如 "cd"、"sh"）会误伤，至少 4 个字符才纳入
        if (base.length() >= 4) {
            set.add(base);
        }
    }

    /** 解析 {@code ps -eo pid=,ppid=,args=} 的输出。 */
    private List<Proc> ps() throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/ps", "-eo", "pid=,ppid=,args=");
        pb.redirectErrorStream(false);
        Process p = pb.start();
        List<Proc> list = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                Proc proc = parse(line);
                if (proc != null) {
                    list.add(proc);
                }
            }
        }
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return list;
    }

    /** 解析一行。畸形行返回 null 而不是抛异常。 */
    static Proc parse(String line) {
        if (line == null) {
            return null;
        }
        String s = line.trim();
        if (s.isEmpty()) {
            return null;
        }
        // args 里含空格，只能按前两段切
        String[] parts = s.split("\\s+", 3);
        if (parts.length < 3) {
            return null;
        }
        try {
            return new Proc(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 先礼貌后强硬，和 AcpClient.close 同一个套路。 */
    private static boolean kill(long pid) {
        ProcessHandle h = ProcessHandle.of(pid).orElse(null);
        if (h == null || !h.isAlive()) {
            return true;
        }
        h.destroy();
        try {
            h.onExit().get(3, TimeUnit.SECONDS);
            return true;
        } catch (Exception ignored) {
            h.destroyForcibly();
            return true;
        }
    }
}
