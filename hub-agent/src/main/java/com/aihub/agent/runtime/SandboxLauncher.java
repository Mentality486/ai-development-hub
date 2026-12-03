package com.aihub.agent.runtime;

import com.aihub.common.HubPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Agent 沙箱：把 Agent 子进程关进 bubblewrap 的 mount namespace 里。
 *
 * <p><b>为什么不是黑名单</b>：现有 {@link PermissionPolicy} 用的是一张子串黑名单，
 * 它拦的是"命令里出现 git push"。实测 {@code bash -c "$(echo Z2l0IHB1c2g= | base64 -d)"}
 * 就能绕过去 —— 黑名单永远追不上 shell 的表达能力。真正管用的是<b>白名单式挂载</b>：
 * 沙箱里只存在我们明确 bind 进去的那几个目录，其余路径在 namespace 里根本不存在，
 * 所以 {@code cat ~/.ssh/id_rsa}、{@code ls /mnt/d}、{@code /var/run/docker.sock}
 * 全是 "No such file or directory"，不需要任何规则去判断。
 *
 * <p><b>挂了什么</b>：
 * <ul>
 *   <li>只读：{@code /usr} {@code /lib} {@code /lib64} {@code /bin} {@code /sbin} {@code /etc}
 *       工具链、{@code ~/.npm-global}（claude / codex / opencode 本体）、
 *       {@code ~/.m2/repository}（Maven 缓存）、{@code ~/projects}（项目源码）；</li>
 *   <li>可写：{@link HubPaths#home()}（任务工作区与沙箱 HOME 都在它下面）；</li>
 *   <li>只读覆盖：{@link HubPaths#identity()}（人格文件）—— Agent 不能改自己的规则。</li>
 * </ul>
 *
 * <p><b>为什么 {@code ~/projects} 是只读而不是不挂</b>：任务工作区是 git worktree，
 * 它的 {@code .git} 只是一个指针文件（内容 {@code gitdir: ~/projects/<repo>/.git/worktrees/<x>}）。
 * 不挂主仓库的话，沙箱内 {@code git status} 直接 {@code fatal: not a git repository}，
 * Agent 连自己改了什么都不知道。挂成只读之后：读得到历史、{@code git diff} 正常，
 * 但 {@code git commit} 写不了主仓库的 refs —— <b>"能读历史、不能改历史"正好是我们要的</b>，
 * 提交由 Hub 在沙箱外完成。
 *
 * <p><b>默认关闭</b>：见 {@link SandboxProperties}。开关打开后若环境不满足（没装 bwrap、
 * 目录不存在），{@link #wrap} 退回不加沙箱并打警告 —— 让 Agent 起不来比让它跑在沙箱外更糟，
 * 但这件事必须留在日志里，不能静默。
 */
@Component
public class SandboxLauncher {

    private static final Logger log = LoggerFactory.getLogger(SandboxLauncher.class);

    private final SandboxProperties props;

    public SandboxLauncher(SandboxProperties props) {
        this.props = props;
    }

    /**
     * 沙箱内充当 {@code $HOME} 的目录，不存在则建。
     *
     * <p>为什么不直接用真实 HOME：Agent 把会话历史、缓存、临时文件都往 HOME 下写，
     * 共享等于所有人共用一个 {@code ~/.claude}，A 的对话会出现在 B 的续聊里。
     * 放在 {@link HubPaths#home()} 之下是因为那里是唯一可写挂载点。
     *
     * <p>按 agentKey 分目录：一开始所有 Agent 共用一个 {@code runtime/sandbox-home}，
     * 但池里三个 Agent 是三个独立长驻进程，共用 HOME 就等于 claude 的会话历史
     * 躺在 codex 也能读到的地方 —— 注释里说要避免的事，代码自己没做到。
     *
     * @param agentKey Agent 标识，用于隔离各自的 HOME
     * @return 目录绝对路径；创建失败返回 null（调用方据此退回不沙箱）
     */
    public Path sandboxHome(String agentKey) {
        String sub = agentKey == null || agentKey.isBlank() ? "default" : agentKey.replaceAll("[^a-zA-Z0-9._-]", "_");
        Path p = HubPaths.home().resolve("runtime/sandbox-home").resolve(sub);
        try {
            Files.createDirectories(p);
            return p;
        } catch (IOException e) {
            log.warn("沙箱 HOME 创建失败（{}），本次按无沙箱执行: {}", p, e.getMessage());
            return null;
        }
    }

    /**
     * 把一条命令包进沙箱。
     *
     * @param bashCommand 原命令，等价于 {@code bash -lc <bashCommand>} 的内容
     * @param sandboxHome 沙箱内充当 {@code $HOME} 的目录，与真实 HOME 分开
     * @return 可直接交给 {@code new ProcessBuilder("/bin/bash", "-lc", …)} 的命令串
     */
    public String wrap(String bashCommand, Path sandboxHome) {
        if (!props.isEnabled()) {
            return bashCommand;
        }
        try {
            return shellQuote(buildArgv(bashCommand, sandboxHome));
        } catch (RuntimeException e) {
            // 退回不沙箱，但必须留痕：静默降级会让人以为隔离生效了
            log.warn("沙箱包装失败，本次按无沙箱执行: {}", e.getMessage());
            return bashCommand;
        }
    }

    /** 构造 bwrap 的完整 argv。包级可见是为了单测能直接断言参数。 */
    List<String> buildArgv(String bashCommand, Path sandboxHome) {
        if (bashCommand == null || bashCommand.isBlank()) {
            throw new IllegalArgumentException("命令为空");
        }
        Path home = requireDir(sandboxHome, "沙箱 HOME");
        Path hubHome = HubPaths.home();
        Path userHome = Path.of(System.getProperty("user.home", "/root"));

        List<String> a = new ArrayList<>();
        a.add(props.getBwrap());
        // 基础只读工具链。每个都先判断存在：少挂一个时 bwrap 会直接报错退出。
        for (String p : List.of("/usr", "/lib", "/lib64", "/bin", "/sbin", "/etc")) {
            roBind(a, Path.of(p));
        }
        a.add("--proc");
        a.add("/proc");
        a.add("--dev");
        a.add("/dev");

        // Agent 本体与 Java/Node 依赖。
        roBind(a, userHome.resolve(".npm-global"));
        roBind(a, userHome.resolve(".m2/repository"));
        // 项目源码：读得到（worktree 的 .git 指针要指向这里），写不了。
        roBind(a, userHome.resolve("projects"));

        // 可写区：任务工作区与自己那份 HOME 都在 AI Hub 根目录下。
        bind(a, hubHome);
        // 人格文件单独盖回只读：Agent 不能改自己的规则，也不能改别人的。
        //
        // 这里必须用 roBindGuarded 而不是 roBind：identity 目录在全新部署上还不存在，
        // 而 roBind 遇到不存在的路径是"跳过"，于是这个挂载消失、identity 被留在
        // 上面那条可写的 hubHome 里 —— 只读保护静默失效，Agent 反而能改自己的规则。
        // 本地目录早就存在所以一直没暴露，CI 上（干净 HOME）从沙箱那个提交起就红。
        roBindGuarded(a, HubPaths.identity(), hubHome);

        a.add("--unshare-pid");
        a.add("--unshare-ipc");
        a.add("--unshare-uts");
        // Hub 一死，沙箱内的进程树跟着死。这从源头掐掉孤儿 Agent：
        // 之前只 destroy bash，node 被 init 领养后继续跑，实测泄漏过 68 个 codex-acp、吃 5.6G。
        a.add("--die-with-parent");
        // 显式给 cwd：不指定的话 bwrap 沿用 JVM 的 cwd，而宿主可能是从任意目录起的 jar
        // （systemd 里是 /，手工是 ~/projects/ai-development-hub），一旦那个目录没被挂进来
        // 就直接 "Can't chdir"。任务真正的工作目录由 session/new 的 cwd 参数决定，与这里无关。
        a.add("--chdir");
        a.add(hubHome.toString());
        a.add("--setenv");
        a.add("HOME");
        a.add(home.toString());
        // PATH 必须显式给：沙箱内 $HOME 换了，{@code bash -l} 读 /etc/profile 重新算出来的
        // PATH 不含 ~/.npm-global/bin（那是原 HOME 下的目录），于是 claude/opencode 全部 command not found。
        // 实测就是这么挂的：沙箱能跑、git 能用，但 Agent 本体"不见了"。
        a.add("--setenv");
        a.add("PATH");
        a.add(HubPaths.withNpmGlobalBin("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"));
        a.add("--");
        a.add("/bin/bash");
        a.add("-lc");
        a.add(bashCommand);
        return a;
    }

    private void bind(List<String> a, Path src) {
        if (src == null || !Files.isDirectory(src)) {
            return;
        }
        a.add("--bind");
        a.add(src.toString());
        a.add(src.toString());
    }

    private void roBind(List<String> a, Path src) {
        if (src == null || !Files.exists(src)) {
            return;
        }
        a.add("--ro-bind");
        a.add(src.toString());
        a.add(src.toString());
    }

    /**
     * 只读挂载一个"必须只读"的目录；目录不存在就先建出来。
     *
     * <p>与 {@link #roBind} 的区别在于：{@code roBind} 对不存在的路径是静默跳过，
     * 这在工具链（{@code ~/.npm-global} 没装就没有）上是合理的，但在
     * <b>安全边界</b>上是错的 —— 跳过意味着该路径落在上一层可写挂载里，保护直接消失
     * 且没有任何报错。
     *
     * <p>实测：全新部署里 {@code ~/ai-hub/identity} 还不存在（人格文件由用户首次打开
     * 「AI 身份」页才生成），于是 identity 被包在可写的 hubHome 里，
     * Agent 能改自己的规则。本机目录早就存在，所以这个问题只在 CI 上暴露。
     *
     * @param src     要只读挂载的目录
     * @param parent  它所属的可写挂载点，仅在创建失败时用于提示
     */
    private void roBindGuarded(List<String> a, Path src, Path parent) {
        if (src == null) {
            return;
        }
        if (!Files.exists(src)) {
            try {
                Files.createDirectories(src);
            } catch (IOException e) {
                // 建不出来只能跳过，但必须显著告警：这是"隔离生效了"的假象
                log.error("无法创建 {}（{}），本次沙箱内它可能落在可写区 {}", src, e.getMessage(), parent);
                return;
            }
        }
        a.add("--ro-bind");
        a.add(src.toString());
        a.add(src.toString());
    }

    private Path requireDir(Path p, String what) {
        if (p == null) {
            throw new IllegalArgumentException(what + "为空");
        }
        Path abs = p.toAbsolutePath().normalize();
        if (!Files.isDirectory(abs)) {
            throw new IllegalArgumentException(what + "不是目录: " + abs);
        }
        return abs;
    }

    /**
     * 逐个参数加单引号。
     *
     * <p>不用 {@code String.join(" ")}：命令里带空格或引号（几乎必然）会被拆成多个参数，
     * 而这里最怕的就是"看起来包装成功了、实际命令被改写"。
     */
    private static String shellQuote(List<String> argv) {
        StringBuilder sb = new StringBuilder();
        for (String s : argv) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append('\'').append(s.replace("'", "'\\''")).append('\'');
        }
        return sb.toString();
    }
}
