package com.aihub.runtime.worktree;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.HubPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Git Worktree 管理：为每个任务开一个独立工作副本。
 *
 * <p><b>为什么非用 worktree 不可</b>：需求明确要求"每个开发任务优先使用独立 Git Worktree，
 * 避免多个 Agent 同时修改同一个工作目录"。这不是讲究 —— 两个 Agent 在同一个目录里改代码，
 * 结果会是两边改动交织、谁也说不清哪行是谁写的，diff 也无法归属到具体任务。
 *
 * <p>worktree 相比"整个 clone 一份"的好处：共享同一个 .git 对象库，
 * 起一个只要几百毫秒、占几 MB，而不是再复制一整套仓库。
 *
 * <p><b>安全边界</b>：worktree 根目录固定在 {@code ~/ai-hub/worktrees} 下，
 * 路径由任务号拼出来，不接受外部传入的任意路径 —— 否则这个接口就成了
 * "在任意位置创建/删除目录"的入口。
 */
@Service
public class WorktreeService {

    private static final Logger log = LoggerFactory.getLogger(WorktreeService.class);

    /** git 命令的默认超时。clone/worktree 偶发卡在网络上，不设超时会把线程占死。 */
    private static final int GIT_TIMEOUT_SECONDS = 180;

    private static Path root() {
        return HubPaths.worktrees();
    }

    /**
     * 为任务创建一个 worktree。
     *
     * @param projectPath 项目主工作副本（WSL 原生路径，必须已存在且是 git 仓库）
     * @param taskNo      任务号，用作分支名与目录名
     * @param baseBranch  从哪个分支拉出来；为空用项目默认分支
     * @param createBranch 是否新建分支。复用已有分支时应传 false
     * @return 创建结果
     */
    public WorktreeResult create(String projectPath, String taskNo, String baseBranch, boolean createBranch) {
        Path repo = requireGitRepo(projectPath);
        String safeTaskNo = sanitize(taskNo);
        Path target = root().resolve(safeTaskNo).toAbsolutePath().normalize();

        if (!target.startsWith(root().toAbsolutePath().normalize())) {
            // sanitize 已经挡掉了 ../，这里是第二道防线
            throw new BusinessException(ErrorCode.PARAM_INVALID, "非法的任务号：" + taskNo);
        }
        if (Files.exists(target)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "任务工作区已存在：" + target + "。同一任务不要重复创建 worktree，先清理旧的");
        }

        try {
            Files.createDirectories(root());
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "创建工作区根目录失败：" + root() + "（" + e.getMessage() + "）");
        }

        String branch = "task/" + safeTaskNo;
        List<String> cmd = new ArrayList<>(List.of("git", "-C", repo.toString(), "worktree", "add"));
        if (createBranch) {
            cmd.add("-b");
            cmd.add(branch);
            cmd.add(target.toString());
            if (baseBranch != null && !baseBranch.isBlank()) {
                cmd.add(baseBranch.trim());
            }
        } else {
            cmd.add(target.toString());
            cmd.add(branch);
        }

        Exec out = exec(cmd, repo);
        if (out.code() != 0) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "创建 worktree 失败：" + out.stderr().trim() + "\n命令：" + String.join(" ", cmd));
        }
        log.info("已为任务 {} 创建 worktree：{}（分支 {}，基线 {}）",
                safeTaskNo, target, branch, baseBranch == null ? "HEAD" : baseBranch);
        return new WorktreeResult(target.toString(), branch, repo.toString());
    }

    /**
     * 清理任务的 worktree。
     *
     * <p><b>为什么不直接 rm -rf</b>：worktree 在仓库的 {@code .git/worktrees/} 下有登记，
     * 直接删目录会在仓库里留下悬空登记，之后 {@code git worktree list} 会报错、同名分支也删不掉。
     * 必须走 {@code git worktree remove}。
     *
     * <p>有未提交改动时会拒绝删除（git 自己的保护）。这是对的 —— 那些改动可能正是
     * 用户想留着的东西。要强删需显式传 {@code force}。
     */
    public void remove(String projectPath, String taskNo, boolean force) {
        Path repo = requireGitRepo(projectPath);
        String safeTaskNo = sanitize(taskNo);
        Path target = root().resolve(safeTaskNo).toAbsolutePath().normalize();

        List<String> cmd = new ArrayList<>(List.of("git", "-C", repo.toString(), "worktree", "remove"));
        if (force) {
            cmd.add("--force");
        }
        cmd.add(target.toString());

        Exec out = exec(cmd, repo);
        if (out.code() != 0) {
            String err = out.stderr().trim();
            if (err.contains("contains modified or untracked files")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "工作区里还有未提交的改动，不能直接清理，" + target
                                + "。先确认这些改动要不要保留，确实不要了再强制清理");
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "清理 worktree 失败：" + err);
        }
        // 顺带删掉任务分支：留着会让下次同名任务撞上"分支已存在"
        exec(List.of("git", "-C", repo.toString(), "branch", "-D", "task/" + safeTaskNo), repo);
        log.info("已清理任务 {} 的 worktree 与分支", safeTaskNo);
    }

    /** 列出某仓库当前的所有 worktree（含主工作副本）。 */
    public List<WorktreeInfo> list(String projectPath) {
        Path repo = requireGitRepo(projectPath);
        Exec out = exec(List.of("git", "-C", repo.toString(), "worktree", "list", "--porcelain"), repo);
        if (out.code() != 0) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "列出 worktree 失败：" + out.stderr().trim());
        }
        List<WorktreeInfo> list = new ArrayList<>();
        String path = null;
        String branch = null;
        for (String line : out.stdout().split("\n")) {
            String l = line.trim();
            if (l.startsWith("worktree ")) {
                path = l.substring("worktree ".length());
            } else if (l.startsWith("branch ")) {
                branch = l.substring("branch ".length()).replace("refs/heads/", "");
            } else if (l.isEmpty() && path != null) {
                list.add(new WorktreeInfo(path, branch));
                path = null;
                branch = null;
            }
        }
        if (path != null) {
            list.add(new WorktreeInfo(path, branch));
        }
        return list;
    }

    /** Worktree 路径是否位于本系统的托管根目录下（用于判断能不能自动清理）。 */
    public boolean managed(String worktreePath) {
        return worktreePath != null && !worktreePath.isBlank()
                && Path.of(worktreePath).toAbsolutePath().normalize()
                        .startsWith(root().toAbsolutePath().normalize());
    }

    // ---------------------------------------------------------------- 内部

    private Path requireGitRepo(String projectPath) {        if (projectPath == null || projectPath.isBlank()) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, "项目路径不能为空");
        }
        Path repo = Path.of(projectPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(repo)) {
            throw new BusinessException(ErrorCode.PROJECT_PATH_INVALID, "项目目录不存在：" + repo);
        }
        if (!Files.exists(repo.resolve(".git"))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不是 Git 仓库（没有 .git）：" + repo + "。worktree 依赖 Git，请先在项目里 git init 或 clone");
        }
        return repo;
    }

    /** 任务号会进目录名与分支名，只允许安全字符。 */
    static String sanitize(String taskNo) {
        if (taskNo == null || taskNo.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "任务号不能为空");
        }
        String s = taskNo.trim().replaceAll("[^A-Za-z0-9_.-]", "-");
        // .. 会穿越到根目录之外；纯 . 开头会被 git 拒绝作为分支名
        s = s.replace("..", "-");
        if (s.isBlank() || s.equals(".") || s.equals("-")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "非法任务号：" + taskNo);
        }
        if (s.length() > 64) {
            s = s.substring(0, 64);
        }
        return s;
    }

    private record Exec(int code, String stdout, String stderr) {
    }

    private Exec exec(List<String> cmd, Path workDir) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile());
            // git 在找不到仓库时会尝试往上找父目录，GIT_CEILING 把它限制住，
            // 避免"项目不是仓库时误把外层仓库当目标"
            pb.environment().put("GIT_CEILING_DIRECTORIES", workDir.getParent() == null
                    ? workDir.toString() : workDir.getParent().toString());
            // 非交互：git 有时会尝试读 stdin 要凭据，会把进程挂住
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process p = pb.start();
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Exec(-1, stdout, "git 命令超时（" + GIT_TIMEOUT_SECONDS + " 秒）");
            }
            return new Exec(p.exitValue(), stdout, stderr);
        } catch (IOException e) {
            return new Exec(-1, "", "执行 git 失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Exec(-1, "", "执行 git 被中断");
        }
    }

    /** 创建结果。 */
    public record WorktreeResult(String path, String branch, String repoPath) {
    }

    /** 一条 worktree 记录。 */
    public record WorktreeInfo(String path, String branch) {
    }
}
