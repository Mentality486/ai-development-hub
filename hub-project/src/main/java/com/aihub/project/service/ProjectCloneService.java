package com.aihub.project.service;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 把一个 Git 远程仓库克隆到指定的本地路径。
 *
 * <p><b>为什么要异步</b>：一个真实项目 clone 下来几十秒到几分钟都正常，
 * 而前端 HTTP 超时是 15 秒。同步做的话，请求先超时、后端还在跑，
 * 用户看到报错却不知道到底有没有克隆成功，重试几次就会撞上"目录非空"。
 * 所以这里返回一个任务 id，前端轮询拿实时日志 —— 用户能看到
 * {@code Receiving objects: 45%} 在动，就知道没卡死。
 *
 * <p><b>为什么不用 shell</b>：全程 {@link ProcessBuilder(List)} 传参数数组，
 * URL 和路径都不进 shell，不存在拼接注入。另外用 {@code --} 隔开选项与参数，
 * 防止 URL 形如 {@code --upload-pack=...} 被 git 当成参数解析。
 */
@Service
public class ProjectCloneService {

    private static final Logger log = LoggerFactory.getLogger(ProjectCloneService.class);

    /** 克隆超时。私有仓库走 HTTPS 时常常卡在等凭据，不设上限会把进程永久占住。 */
    private static final int TIMEOUT_SECONDS = 900;

    /** 每个任务最多保留多少行日志。clone 的输出行数不可控，不截断会吃光内存。 */
    private static final int MAX_LOG_LINES = 600;

    /**
     * 允许的 Git 地址形态。
     *
     * <p>刻意不放行裸本地路径（{@code /home/a/repo}）和 {@code file://}：
     * 那等于让这个接口变成"从服务器任意目录复制一份出来"，而它的用途只是
     * 从远端拉代码。确需本地路径时应当用 {@code /mnt} 之外的方式手工 clone。
     */
    private static final List<Pattern> ALLOWED_URLS = List.of(
            Pattern.compile("^https?://\\S+$"),
            Pattern.compile("^ssh://\\S+$"),
            Pattern.compile("^git://\\S+$"),
            // scp 风格：git@github.com:org/repo.git
            Pattern.compile("^[A-Za-z0-9._-]+@[A-Za-z0-9._-]+:\\S+$"));

    private final Map<String, CloneJob> jobs = new ConcurrentHashMap<>();

    /**
     * 克隆时是否走 HTTP 代理。
     *
     * <p>这台机器直连 GitHub 是不通的（实测 20 秒超时，走 127.0.0.1:7897 才 200），
     * 而 ProcessBuilder 默认继承父进程环境变量 —— 后端服务是 systemd 起来的，
     * 环境里没有 http_proxy，所以 git 也直连，最后表现为"克隆卡住然后超时"。
     * 这里留一个可配的口子，填了就只作用于 git 子进程，不影响别的出网请求。
     */
    private final String proxy;

    public ProjectCloneService(
            @org.springframework.beans.factory.annotation.Value("${aihub.git.proxy:}") String proxy) {
        this.proxy = proxy == null ? "" : proxy.strip();
    }

    /** 克隆任务的对外快照。 */
    public record CloneState(String id, String gitUrl, String targetPath, String status,
                             List<String> log, String error, boolean finished, boolean ok) {
    }

    /** 一个正在跑或已结束的克隆。字段全部由 this 锁保护。 */
    private static final class CloneJob {
        private final String id;
        private final String gitUrl;
        private final String targetPath;
        private final List<String> log = new ArrayList<>();
        private String status = "RUNNING";
        private String error;
        private Process process;

        private CloneJob(String id, String gitUrl, String targetPath) {
            this.id = id;
            this.gitUrl = gitUrl;
            this.targetPath = targetPath;
        }

        private synchronized void line(String s) {
            if (log.size() < MAX_LOG_LINES) {
                log.add(s);
            } else if (log.size() == MAX_LOG_LINES) {
                log.add("（日志过长，后面的不再记录）");
            }
        }

        private synchronized void finish(String st, String err) {
            this.status = st;
            this.error = err;
        }

        private synchronized CloneState snapshot() {
            boolean finished = !"RUNNING".equals(status);
            // SKIPPED 也算成功：本地已经有仓库，用户的下一步和克隆成功后完全一样
            return new CloneState(id, gitUrl, targetPath, status, List.copyOf(log), error,
                    finished, "DONE".equals(status) || "SKIPPED".equals(status));
        }
    }

    /**
     * 启动一次克隆，立刻返回任务 id。
     *
     * @param gitUrl      远端地址
     * @param targetPath  克隆到哪（WSL Linux 绝对路径）
     * @param branch      想要的分支；空 = 用远端默认分支
     */
    public String startClone(String gitUrl, String targetPath, String branch) {
        String url = normalizeUrl(gitUrl);
        String target = normalizeTarget(targetPath);
        // 本地已经有仓库就直接收摊，不拉、不覆盖、不报错
        String skipReason = skipIfRepoPresent(target, url);
        if (skipReason != null) {
            String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            CloneJob job = new CloneJob(id, url, target);
            jobs.put(id, job);
            skipReason.lines().forEach(job::line);
            job.finish("SKIPPED", null);
            log.info("跳过克隆：{}（已有仓库）", target);
            return id;
        }
        checkTargetUsable(target);

        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        CloneJob job = new CloneJob(id, url, target);
        jobs.put(id, job);

        Thread t = new Thread(() -> run(job, branch), "git-clone-" + id);
        t.setDaemon(true);
        t.start();

        log.info("开始克隆 {} → {}（任务 {}）", url, target, id);
        return id;
    }

    /** 查任务状态。任务不存在（服务重启过）时说清楚，而不是报"系统内部错误"。 */
    public CloneState state(String id) {
        CloneJob job = jobs.get(id);
        if (job == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "克隆任务不存在或已过期（后端重启会清空进行中的克隆）。"
                            + "请检查目标目录：如果已经有 .git，说明其实克隆成功了，直接注册即可。");
        }
        return job.snapshot();
    }

    private void run(CloneJob job, String branch) {
        try {
            Path target = Path.of(job.targetPath);
            // git clone 只创建最后一级目录，父目录必须已存在
            Path parent = target.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
                job.line("[hub] 已创建父目录 " + parent);
            }

            ProcessBuilder pb = new ProcessBuilder("git", "clone", "--progress", "--",
                    job.gitUrl, target.toString());
            pb.directory(parent == null ? Path.of("/").toFile() : parent.toFile());
            // 非交互：私有仓库走 HTTPS 时 git 会弹进 stdin 要用户名密码，
            // 无终端环境下这个进程会永远挂着。置 0 让它立刻失败并报原因。
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            // 这里刻意不设 GIT_HTTP_LOW_SPEED_LIMIT/TIME。
            // 初版设了 1000 字节/30 秒，实测把一个正常但偏慢的克隆直接掐断了 ——
            // 报错是 "Operation too slow"，看起来像网络坏了，其实是自己设的门槛。
            // 慢由外层 TIMEOUT_SECONDS 兜底，别在传输层再判一次死。
            if (!proxy.isEmpty()) {
                pb.environment().put("http_proxy", proxy);
                pb.environment().put("https_proxy", proxy);
                job.line("[hub] 走代理 " + proxy);
            }
            pb.redirectErrorStream(true);

            Process p = pb.start();
            synchronized (job) {
                job.process = p;
            }

            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    // git 用 \r 刷进度，readLine 已经把 \r 当行尾切过了，这里不重复处理
                    String s = line.replace('\r', ' ').strip();
                    if (!s.isEmpty()) {
                        job.line(s);
                    }
                }
            }

            boolean done = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                job.finish("FAILED", "克隆超时（" + TIMEOUT_SECONDS + " 秒）。"
                        + "常见原因：仓库太大、网络太慢、或私有仓库在等凭据。");
                return;
            }
            if (p.exitValue() != 0) {
                job.finish("FAILED", explainFailure(job.gitUrl, p.exitValue()));
                return;
            }

            // 分支校正：clone 拿的是远端默认分支，用户要的可能是别的
            if (branch != null && !branch.isBlank()) {
                switchBranch(job, Path.of(job.targetPath), branch.strip());
            }
            job.finish("DONE", null);
            log.info("克隆完成：{} → {}", job.gitUrl, job.targetPath);
        } catch (IOException e) {
            job.finish("FAILED", "执行 git clone 失败：" + e.getMessage());
            log.warn("克隆失败 {} → {}：{}", job.gitUrl, job.targetPath, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.finish("FAILED", "克隆被中断");
        } catch (RuntimeException e) {
            job.finish("FAILED", "克隆过程中出错：" + e.getMessage());
            log.warn("克隆异常 {} → {}", job.gitUrl, job.targetPath, e);
        }
    }

    /** 切到用户指定的分支；失败不算克隆失败，只是记一条说明。 */
    private void switchBranch(CloneJob job, Path repo, String branch) {
        String current = git(repo, job, "rev-parse", "--abbrev-ref", "HEAD");
        if (branch.equals(current)) {
            return;
        }
        // 先看远端有没有这个分支，避免 checkout 报一堆无关的错
        String remote = git(repo, job, "ls-remote", "--heads", "origin", branch);
        if (remote == null || remote.isBlank()) {
            job.line("[hub] 远端没有分支 " + branch + "，保持默认分支 " + current);
            return;
        }
        String err = gitErr(repo, job, "checkout", branch);
        if (err != null && !err.isBlank()) {
            job.line("[hub] 切换到分支 " + branch + " 失败，仍是 " + current + "：" + err.strip());
        } else {
            job.line("[hub] 已切换到分支 " + branch);
        }
    }

    /** 跑一条 git 命令，成功返回 stdout，失败返回 null。{@code job} 可为 null（不在任务线程里调用时）。 */
    private String git(Path repo, CloneJob job, String... args) {
        String[] r = execGit(repo, args);
        // 判据用退出码，不能用「stderr 有没有内容」：
        // 成功的命令也可能带警告，而失败的命令也可能什么都没输出。
        // 初版用 r[2] != null 判断，把空的 stderr 当成失败，导致
        // git remote get-url origin 明明读到了地址却报「读不到 origin」。
        if (!"0".equals(r[1])) {
            if (job != null) {
                String why = r[2] == null || r[2].isBlank() ? "退出码 " + r[1] : r[2].strip();
                job.line("[hub] git " + String.join(" ", args) + "：" + why);
            }
            return null;
        }
        return r[0] == null ? null : r[0].strip();
    }

    /** 只要 stderr 有内容就当失败，其余返回 null。 */
    private String gitErr(Path repo, CloneJob job, String... args) {
        String[] r = execGit(repo, args);
        // execGit 的退出码统一是 String（"0" 成功 / "-1" 没能执行），
        // 用 equals 比，别写成 == 0
        if ("0".equals(r[1])) {
            return null;
        }
        return r[2] == null || r[2].isBlank() ? "退出码 " + r[1] : r[2];
    }

    /** @return [stdout, exitCode, stderr]，exitCode 为 -1 表示没能执行 */
    private String[] execGit(Path repo, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toString());
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new String[]{out, "1", "超时"};
            }
            return new String[]{out, String.valueOf(p.exitValue()), err};
        } catch (IOException e) {
            return new String[]{null, "-1", e.getMessage()};
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new String[]{null, "-1", "被中断"};
        }
    }

    /**
     * 把 git 的退出码翻译成人能照着做的建议。
     *
     * <p>裸的 {@code exit code 128} 对用户毫无意义，而这几类失败的处置方式完全不同：
     * 地址错要改地址，没权限要配密钥，目录非空要换路径。分不清就只能瞎试。
     */
    private String explainFailure(String url, int exitCode) {
        String base = "git clone 失败（退出码 " + exitCode + "）。";
        return base + "常见原因与处置：\n"
                + "· 私有仓库没配凭据 —— HTTPS 需要把 token 拼进地址，"
                + "或改用 SSH 地址（本机 ~/.ssh 里的密钥要已在 GitLab/GitHub 登记）；\n"
                + "· 地址写错或仓库不存在 —— 检查 " + url + "；\n"
                + "· 网络不通 —— 公司内网 GitLab 需要连对应网络。\n"
                + "详细原因见上面的日志最后几行。";
    }

    // ------------------------------------------------------------------ 入参校验

    /** 地址校验。拒绝控制字符与首字符是 {@code -} 的输入（后者会被 git 当选项）。 */
    private String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Git 地址不能为空");
        }
        String u = raw.strip();
        if (u.startsWith("-")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "Git 地址不能以 - 开头：" + u);
        }
        // 控制字符进参数数组还好，但会污染日志与界面，直接拒掉
        if (u.chars().anyMatch(c -> c < 0x20)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "Git 地址里有控制字符");
        }
        for (Pattern p : ALLOWED_URLS) {
            if (p.matcher(u).matches()) {
                return u;
            }
        }
        throw new BusinessException(ErrorCode.PARAM_INVALID,
                "不支持这种 Git 地址：" + u + "。请填 http(s)://、ssh://、git:// "
                        + "或以 用户名@主机:路径 形式（如 git@gitlab.example.com:mk/pms.git）");
    }

    /** 目标路径校验：只接受 WSL 原生路径，不允许根目录。 */
    private String normalizeTarget(String raw) {
        try {
            return WslPath.normalize(raw);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, e.getMessage());
        }
    }

    /**
     * 本地已经有仓库时就别拉了。
     *
     * <p>这个功能只在「这台机器上还没有这份代码」时才有意义。已经有仓库还去 clone，
     * 要么报「目录非空」把人拦住，要么重拉一遍覆盖用户本地未提交的改动 ——
     * 两种情况都是错的。所以先看目标目录：
     * 已经是 Git 仓库就跳过，并把本地 remote 是什么顺手告诉用户，
     * 免得他填错了地址还以为已经拉下来了。
     *
     * @return null 表示继续克隆；非 null 是多行日志，任务状态会是 SKIPPED
     */
    private String skipIfRepoPresent(String target, String url) {
        Path p = Path.of(target);
        if (!Files.exists(p) || !Files.exists(p.resolve(".git"))) {
            // 不存在、或空目录（没有 .git）→ 该拉就拉，交给下面的 checkTargetUsable 判
            return null;
        }
        String localUrl = git(p, null, "remote", "get-url", "origin");
        StringBuilder sb = new StringBuilder();
        sb.append("[hub] 本地已有仓库，不重复拉取：").append(target);
        if (localUrl != null && !localUrl.isBlank()) {
            sb.append('\n').append("[hub] 本地 origin = ").append(localUrl.strip());
            if (!sameRemote(localUrl.strip(), url)) {
                // 不算失败：用户可能就是想把现有目录登记进来。
                // 但要说清楚，否则"地址填了却没拉"会让人以为功能坏了。
                sb.append('\n').append("[hub] 注意：这个地址和你填的不一样（你填的是 ")
                        .append(url).append("）。本次没有改变本地代码，")
                        .append("直接注册就会用现有目录；要换代码请换一个新目录。");
            }
        } else {
            sb.append('\n').append("[hub] 但读不到它的 origin 远程地址，本地可能没配 remote。")
                    .append("本次不做任何改动。");
        }
        return sb.toString();
    }

    /**
     * 两个 Git 地址是不是指同一个仓库。
     *
     * <p>同一个仓库有很多写法：末尾带不带 {@code .git}、http 还是 ssh、
     * 有没有用户名。这里只做保守归一化（去空白、去末尾斜杠、去末尾 {@code .git}、
     * 忽略大小写），判不出来就当不同 —— 宁可多提示一句，也不要假装一致。
     */
    private static boolean sameRemote(String a, String b) {
        return canon(a).equals(canon(b));
    }

    private static String canon(String raw) {
        String s = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".git")) {
            s = s.substring(0, s.length() - 4);
        }
        // scp 风格与 URL 风格指向同一仓库时也能对上：git@host:org/repo ↔ ssh://git@host/org/repo
        s = s.replace("ssh://", "").replace("https://", "").replace("http://", "");
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        return s.replace(':', '/');
    }

    /**
     * 目标目录能不能用来 clone。
     *
     * <p>三种情况分开说，因为用户的下一步动作完全不同：
     * 不存在 → 直接克隆；空目录 → 直接克隆进去；非空 → 必须换路径或先清理。
     * 已经是个 git 仓库的，明确告诉"已经有了，别再克隆".
     */
    private void checkTargetUsable(String target) {
        Path p = Path.of(target);
        if (!Files.exists(p)) {
            return;
        }
        if (!Files.isDirectory(p)) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "目标路径已存在且不是目录：" + target);
        }
        if (Files.exists(p.resolve(".git"))) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "目标路径已经是一个 Git 仓库：" + target
                            + "。不用再克隆，直接填这个路径注册项目即可。"
                            + "想换一份干净的代码，请换一个新目录。");
        }
        boolean empty;
        try (Stream<Path> s = Files.list(p)) {
            empty = s.findAny().isEmpty();
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "读不了目标目录：" + target + "（" + e.getMessage() + "）");
        }
        if (!empty) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID,
                    "目标目录不是空的：" + target
                            + "。git clone 只能写进不存在的目录或空目录 —— "
                            + "否则会把已有文件混进仓库。请换一个新目录，"
                            + "或先手工清空它。");
        }
    }
}
