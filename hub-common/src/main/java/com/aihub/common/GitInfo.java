package com.aihub.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 查工作目录的真实 git 信息。
 *
 * <p><b>为什么需要它</b>：任务表里的 {@code branch_name} 曾经是按任务号拼出来的
 * —— {@code "hub/" + taskNo.toLowerCase().replace("task-", "task-")}。那个
 * {@code replace} 是空操作（把 {@code task-} 换成 {@code task-}），作者显然想改前缀
 * 却没改；而 worktree 实际建出来的分支是 {@code task/<slug>}。于是库里记的
 * {@code hub/task-10106} 在仓库里根本不存在，页面还把它显示给用户看。
 *
 * <p>结论：分支名不能猜，只能问 git。这里的每个方法都<b>不抛异常</b> ——
 * 拿不到就返回 null，调用方如实记 null。宁可显示"未知"，也不显示一个假值。
 */
public final class GitInfo {

    private static final int TIMEOUT_SECONDS = 15;

    private GitInfo() {
    }

    /**
     * 当前分支名。
     *
     * <p>detached HEAD 时 {@code rev-parse --abbrev-ref HEAD} 返回字面量 {@code HEAD}，
     * 那不是分支名，返回 null 更诚实。
     */
    public static String branchOf(String dir) {
        String out = run(dir, "rev-parse", "--abbrev-ref", "HEAD");
        if (out == null) {
            return null;
        }
        String s = out.trim();
        if (s.isEmpty() || "HEAD".equals(s)) {
            return null;
        }
        return s;
    }

    /** 当前提交 sha。 */
    public static String headSha(String dir) {
        String out = run(dir, "rev-parse", "HEAD");
        if (out == null) {
            return null;
        }
        String s = out.trim();
        return s.isEmpty() ? null : s;
    }

    /** 这个目录是不是 git 工作区（worktree 的 {@code .git} 是文件而不是目录，所以看 rev-parse 更可靠）。 */
    public static boolean isRepo(String dir) {
        return run(dir, "rev-parse", "--is-inside-work-tree") != null;
    }

    /**
     * 跑一条只读 git 命令，失败返回 null。
     *
     * <p>合并 stderr：排查时分开看两股流没有额外信息，而 readAllBytes 只读一股会导致管道写满卡死。
     */
    private static String run(String dir, String... args) {
        if (dir == null || dir.isBlank()) {
            return null;
        }
        java.nio.file.Path p = java.nio.file.Path.of(dir);
        if (!java.nio.file.Files.isDirectory(p)) {
            return null;
        }
        java.util.ArrayList<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir);
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            // 非交互：git 有时会尝试读 stdin 要凭据，会把进程挂住
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process proc = pb.start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            return proc.exitValue() == 0 ? out : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
