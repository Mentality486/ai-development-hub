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
            if (err.contains("is not a working tree")) {
                // 这个路径不在仓库的 worktree 登记里 —— 目录可能早就被人手工删了、
                // 或者登记被 prune 过（实测有三个任务是这种死链：任务详情页永远
                // 显示一个不存在的路径，回收器每小时都失败一次）。
                //
                // 这里没有东西可删，该做的是清掉可能残留的登记、再按"已合并才删"
                // 的老规矩处理分支，然后当作成功 —— 否则这些任务永远回收不掉。
                //
                // 注意：这条分支是<b>从错误里恢复</b>，不是在删之前预判。
                // 实测过 `git worktree remove` 对"登记还在、目录不见了"的情况
                // 自己就能成功（exit 0），只有"根本没登记"才报这个错。
                // 与其猜，不如让它先试，试完再看错误。
                Exec pruned = exec(List.of("git", "-C", repo.toString(), "worktree", "prune"), repo);
                if (pruned.code() != 0) {
                    log.warn("清理悬空 worktree 登记失败：{}", firstLine(pruned.stderr()));
                }
                dropBranchIfMerged(repo, safeTaskNo);
                log.info("任务 {} 的工作区不在登记里（目录多半已被人手工删掉），已清掉残留登记",
                        safeTaskNo);
                return;
            }
            if (err.contains("contains modified or untracked files")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "工作区里还有未提交的改动，不能直接清理，" + target
                                + "。先确认这些改动要不要保留，确实不要了再强制清理");
            }
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "清理 worktree 失败：" + err);
        }
        // 分支不能无条件删。
        //
        // 修复前这里是无条件 `git branch -D task/<slug>`，注释写的是"留着会让下次
        // 同名任务撞上分支已存在"。后果实测到了：TASK-10115 的 diff_stat 写着
        // "已本地提交 017d3ac5"，而那个 commit 在主仓库里根本找不到 —— 它落在
        // 任务分支上，而分支被这一行删掉了。于是"任务成功"之后，成果随工作区一起消失，
        // 用户拿到的只有一句统计。
        dropBranchIfMerged(repo, safeTaskNo);
    }

    /**
     * 只有在分支内容已经全在主副本 HEAD 里时才删它。
     *
     * <p>判据用 HEAD 而不是项目配置的默认分支，是因为 remove 不知道项目配置，
     * 而"主副本当前所在的分支"恰好就是用户真正在用的那条。
     *
     * <p>抽成方法是因为现在有两个调用点：正常删目录之后，以及目录已经不存在、
     * 只需 prune 悬空登记那条路径。两处规则必须一样 —— 后者更容易被当成
     * "反正目录都没了、分支也一起删了吧"，而那正是 TASK-10115 丢掉成果的形态。
     */
    private void dropBranchIfMerged(Path repo, String safeTaskNo) {
        boolean merged = exec(List.of("git", "-C", repo.toString(), "merge-base",
                "--is-ancestor", "task/" + safeTaskNo, "HEAD"), repo).code() == 0;
        if (merged) {
            exec(List.of("git", "-C", repo.toString(), "branch", "-D", "task/" + safeTaskNo), repo);
            log.info("已清理任务 {} 的 worktree 与分支（分支内容已在主副本里）", safeTaskNo);
        } else {
            log.info("已清理任务 {} 的 worktree，保留分支 task/{}（里面有还没合并的提交）",
                    safeTaskNo, safeTaskNo);
        }
    }

    /**
     * 把任务分支合并回项目配置的默认分支。
     *
     * <p><b>为什么合并目标必须由调用方给</b>：需求原文是"合并回项目管理里填写的本地分支"，
     * 而不同项目填的默认分支并不一样（有的是 master，有的是 main，有的是 v2.x）。
     * 在这里写死任何一个都会在别的项目上直接错 —— 错的方式还很难看：要么报
     * "分支不存在"，要么合进了用户根本不在用的那条分支，而界面上写着"已合并"。
     *
     * <p><b>为什么只做快进（--ff-only）</b>：非快进合并会产生合并提交，还可能冲突 ——
     * 一旦冲突，主工作副本就停在半合并状态（带 <<<<<<< 标记、index 里有冲突项），
     * 而这是用户自己天天在用的目录，不能让它被我们弄成那样。快进合并不产生新提交、
     * 失败也不改变任何东西，出错时把判断交回给人。代价是目标分支上有别人的新提交时
     * 合不了 —— 那时会明确说"需要人工处理"，而不是偷偷做一个合并提交。
     *
     * <p><b>为什么要求主副本先切到目标分支</b>：合并动的是"当前分支"。若主副本在别的
     * 分支上而我们替它 checkout，等于悄悄改动了用户的工作现场（他的未提交改动会跟着走）。
     * 这种情况宁可拒绝并说清楚要切到哪条分支。
     *
     * @param projectPath  项目主工作副本
     * @param taskNo       worktree 目录名（不是正式任务号，见 {@link #mergeTargetOf}）
     * @param targetBranch 项目配置里的默认分支
     */
    public MergeResult mergeBack(String projectPath, String taskNo, String targetBranch) {
        Path repo = requireGitRepo(projectPath);
        String safeTaskNo = sanitize(taskNo);
        String branch = "task/" + safeTaskNo;
        String target = targetBranch == null ? "" : targetBranch.trim();

        if (target.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "项目没有填写默认分支，无法确定要合并回哪里。"
                            + "请到「项目管理」把这个项目的默认分支补上（例如 master 或 main）——"
                            + "本系统不会替你猜");
        }
        if (revParse(repo, branch) == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "任务分支不存在：" + branch + "。可能是任务还没提交过改动，或者工作区已经被清理掉了");
        }
        if (revParse(repo, target) == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "目标分支不存在：" + target + "。请核对「项目管理」里这个项目的默认分支"
                            + "（现在填的就是这个名字），或确认仓库里是否真的叫这个");
        }
        String head = com.aihub.common.GitInfo.branchOf(repo.toString());
        if (head == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "主工作副本处于游离 HEAD 状态（不在任何分支上），无法合并。请先切到 " + target);
        }
        if (!head.equals(target)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "主工作副本当前在 " + head + " 分支，而合并目标分支是 " + target
                            + "。合并只作用于当前分支，请先 git checkout " + target + " 再试"
                            + "（这里不替你切，是因为切分支会把你未提交的改动一起带走）");
        }
        // 这里**不**因为主副本有未提交改动就提前拒绝。
        //
        // 原来的版本是"主副本只要不干净就整体拦下"，实测下来这条太保守、等于把功能
        // 废掉了：开发机的主副本几乎永远有未提交改动，而 git 自己在真正危险的场景
        // 已经保护得很干净 —— 改动的是无关文件时快进照样成功且 dirty 内容原样保留；
        // 改动的是即将被合并的文件时 git 会拒绝，且拒绝后工作区一个字节都没动。
        // 所以这里让 git 去判，只在它拒绝时把 stderr 翻译成人话。
        Exec m = exec(List.of("git", "-C", repo.toString(), "merge", "--ff-only", branch), repo);
        if (m.code() != 0) {
            String err = (m.stderr() + m.stdout()).trim();
            if (err.contains("would be overwritten by merge")
                    || err.contains("Please commit your changes")
                    || err.contains("unstaged changes")) {
                return new MergeResult(false, branch, target, null,
                        "主工作副本里，有几个文件既有你的未提交改动、又要被这次合并改写"
                                + "（git 原文：" + firstLine(err) + "）。"
                                + "这些文件没有被动过。提交或 git stash 之后再试即可；"
                                + "其它文件不受影响");
            }
            return new MergeResult(false, branch, target, null,
                    "不能快进合并：" + err + "。目标分支上已经有别的提交，需要人工处理"
                            + "（例如先把 " + branch + " rebase 到最新 " + target + " 再合）");
        }
        String sha = com.aihub.common.GitInfo.headSha(repo.toString());
        boolean upToDate = (m.stdout() + m.stderr()).contains("Already up to date")
                || (m.stdout() + m.stderr()).contains("Already up-to-date");
        String msg = upToDate
                ? "无需合并：" + target + " 已经包含 " + branch + " 的全部提交"
                : "已把 " + branch + " 快进合并到 " + target;
        log.info("任务 {}：{}（{}）", safeTaskNo, msg, sha);
        return new MergeResult(true, branch, target, sha, msg);
    }

    /** 解析一个 ref 的 sha；不存在返回 null（不抛异常，调用方自己决定怎么说）。 */
    private String revParse(Path repo, String ref) {
        Exec e = exec(List.of("git", "-C", repo.toString(), "rev-parse", "--verify", "--quiet",
                ref + "^{commit}"), repo);
        if (e.code() != 0) {
            return null;
        }
        String s = e.stdout().trim();
        return s.isEmpty() ? null : s;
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

    /**
     * 这个工作区里还有没有未提交的改动。
     *
     * <p><b>为什么要单独问一句</b>：回收器原来的判据是"有 commit_sha 才敢删"，
     * 方向是对的（怕删掉用户唯一那份成果），但它把"干净的空壳"也一起判死了。
     * 实测 8 个工作区全是干净的，其中 5 个没有提交，照样一年都删不掉。
     *
     * <p>真正危险的是"有未提交的改动"，不是"没有提交"。这两件事只有 git 能回答：
     * {@code git status --porcelain} 输出为空就说明这个工作区里除了已提交的内容
     * 什么都没有，删掉不会丢任何东西。
     *
     * <p><b>为什么不把未跟踪文件单独放宽</b>：构建产物（{@code target/}、
     * {@code node_modules/}）在正常项目里都在 {@code .gitignore} 里，
     * {@code --porcelain} 根本不会列出来 —— 实测那 8 个工作区里有跑过
     * {@code mvn package} 的、跑过前端构建的（416MB），输出全是空。
     * 所以按"有任何输出就算脏"这条简单规则走，既拦得住真改动，也不会被垃圾文件卡住。
     * 反过来给构建产物开白名单才是危险的：判错一次的代价是不可逆的。
     *
     * <p><b>判不出来时按不干净处理</b>：git 报错、超时、路径不在托管范围内 ——
     * 一律返回 false。说"干净"说错一次就删掉了别人的成果，说"不干净"只是多占几天磁盘。
     *
     * @param worktreePath 工作区目录
     * @return true 表示删掉不会丢任何东西（目录已经不存在也算 true）
     */
    public boolean clean(String worktreePath) {
        return dirtyReason(worktreePath) == null;
    }

    /**
     * 这个工作区不能安全删除的原因；能删时返回 {@code null}。
     *
     * <p><b>为什么要回原因而不是一个布尔值</b>：调用方拿到 false 要写日志，
     * 而"工作区里还有未提交的改动"这句话只对其中一种情况成立。实测撞到过
     * {@code worktrees/tasks} 这种根本不是 git 仓库的目录（早期手工留的），
     * 它被描成了"有改动"，里面其实只有一个 README，害人去翻不存在的改动。
     *
     * <p>每种 false 都要说清是哪一种：不是仓库、目录读不了、真有改动。
     */
    public String dirtyReason(String worktreePath) {
        if (worktreePath == null || worktreePath.isBlank() || !managed(worktreePath)) {
            // 不归我们管的不回答"干净" —— 这个答案会被用来决定要不要删
            return "路径不在托管工作区根目录下，不归自动回收管";
        }
        Path wt = Path.of(worktreePath).toAbsolutePath().normalize();
        if (!Files.isDirectory(wt)) {
            // 目录都没了，没有东西可丢。这条同时救掉那批"被人手工删过目录"的死链任务：
            // 它们原来因为 git worktree remove 报 "not a working tree" 永远回收不掉。
            return null;
        }
        if (!Files.exists(wt.resolve(".git"))) {
            // 托管根下面出现不是 git 工作区的目录（早期手工建的、或建到一半失败留下的）。
            // 它跟"有未提交改动"是两回事，混成一句话会让人白翻一遍。
            return "这个目录不是 git 工作区（没有 .git），没法判断有没有改动，先留着";
        }
        Exec out = exec(List.of("git", "-C", wt.toString(), "status", "--porcelain"), wt);
        if (out.code() != 0) {
            return "git 判断不出这个工作区有没有改动（" + firstLine(out.stderr()) + "），保守起见先留着";
        }
        if (out.stdout() == null || out.stdout().isBlank()) {
            return null;
        }
        int lines = out.stdout().trim().split("\n").length;
        return "工作区里有 " + lines + " 个文件没提交";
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

    /** git 的错误信息第一行够用了 —— 后面是 "Aborting" / 提示语，塞进审批单只会变噪音。 */
    static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return (i < 0 ? s : s.substring(0, i)).trim();
    }

    /** 创建结果。 */
    public record WorktreeResult(String path, String branch, String repoPath) {
    }

    /** 一条 worktree 记录。 */
    public record WorktreeInfo(String path, String branch) {
    }

    /**
     * 合并结果。
     *
     * @param merged 是否真的合进去了（false 表示不能快进，原因在 message 里）
     * @param from   源分支（task/xxx）
     * @param to     目标分支（项目配置的默认分支）
     * @param sha    合并后目标分支的 HEAD；失败时为 null
     * @param message 给人看的一句话
     */
    public record MergeResult(boolean merged, String from, String to, String sha, String message) {
    }
}
