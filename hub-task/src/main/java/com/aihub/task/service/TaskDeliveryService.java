package com.aihub.task.service;

import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskDelivery;
import com.aihub.task.mapper.TaskDeliveryMapper;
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
 * 任务交付物：把 Agent 干完活的成果变成人能看、能拿走的东西。
 *
 * <p><b>修的是什么</b>（体检报告 S8）：修复前任务成功了，库里只有一句
 * 「改动文件 3 个」——用户点进任务详情，看不到改了哪些文件、看不到 diff、
 * 也没有任何东西可以拿走。实测过一次：任务报成功、diff_stat 写「改动文件 0 个」，
 * 而实际上 Agent 改了三个文件（其中两个是它顺手"修"的无关测试）。
 * 那个矛盾<b>不是巧合</b>：{@code git status --porcelain | wc -l} 只数行数，
 * 数完之后没有人把真正的改动存下来，于是「0 个」和「改了 3 个」都能自圆其说。
 *
 * <p>所以这里做三件事：
 * <ol>
 *   <li>{@link #collect(Path)} —— 把改动清单、diff 全文、增删行数抓下来；</li>
 *   <li>{@link #commitLocally(Path, String)} —— 按项目配置决定要不要留一个本地提交；</li>
 *   <li>{@link #save} —— 落库，任务详情页与微信汇报都从这一份数据说话。</li>
 * </ol>
 *
 * <p><b>绝不做的事</b>：push、合并主分支、动用户的原始工作副本。需求原文第六条
 * 明确「不允许未经确认自动 Push、合并或部署」，而这里的所有 git 命令都只作用于
 * worktree 目录 —— 它有自己的分支，提交只落在那个分支上。
 */
@Service
public class TaskDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(TaskDeliveryService.class);

    /** 单条 git 命令的超时。diff 在大仓库上会慢，但 60 秒还没完就是不正常了。 */
    private static final int GIT_TIMEOUT_SECONDS = 60;

    /** 改动清单最多列这么多行，再多就没意义了（人也不会一行行看）。 */
    private static final int MAX_LISTED_FILES = 500;

    private final TaskDeliveryMapper deliveryMapper;

    /**
     * 读项目的执行策略（是否允许本地提交）。
     *
     * <p>用 {@code ObjectProvider}：单测里不带它，此时按"允许"处理 —— 与
     * {@code ProjectService.executionPolicy} 的默认值一致（需求「模块七 默认允许」）。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.aihub.project.mapper.ProjectConfigMapper> configMapperProvider;

    public TaskDeliveryService(TaskDeliveryMapper deliveryMapper) {
        this(deliveryMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TaskDeliveryService(TaskDeliveryMapper deliveryMapper,
                               org.springframework.beans.factory.ObjectProvider<
                                       com.aihub.project.mapper.ProjectConfigMapper> configMapperProvider) {
        this.deliveryMapper = deliveryMapper;
        this.configMapperProvider = configMapperProvider;
    }

    /**
     * 这个项目允不允许任务留一个本地提交。
     *
     * <p><b>修的是什么</b>：{@code ProjectService.executionPolicy} 里一直有
     * {@code allowLocalCommit} 这一项、页面上也有这个开关，但全仓<b>没有任何执行路径读它</b>
     * —— 它只被塞进一个给前端看的 Map 里。于是"允许本地提交"这个开关是假的：
     * 关了也一样不提交，开了也一样不提交，两种设置看不出区别。
     *
     * <p>默认 true（需求原文「默认允许：创建本地提交（按配置）」）。
     * 读配置失败也返回 true —— 读不到配置不该变成"悄悄改变行为"。
     */
    public boolean allowLocalCommit(Long projectId) {
        if (projectId == null) {
            return false;
        }
        com.aihub.project.mapper.ProjectConfigMapper m = configMapperProvider == null
                ? null : configMapperProvider.getIfAvailable();
        if (m == null) {
            return true;
        }
        try {
            com.aihub.project.entity.ProjectConfig c = m.selectByKey(projectId, CONFIG_ALLOW_LOCAL_COMMIT);
            return c == null || c.asBoolean();
        } catch (RuntimeException e) {
            log.warn("读项目 {} 的 allow_local_commit 失败，按默认（允许）处理：{}",
                    projectId, e.getMessage());
            return true;
        }
    }

    /** 项目配置里"允许本地提交"的键名，与 {@code ProjectService.executionPolicy} 保持一致。 */
    public static final String CONFIG_ALLOW_LOCAL_COMMIT = "allowLocalCommit";

    /** 项目配置里"允许合并回默认分支"的键名。 */
    public static final String CONFIG_ALLOW_MERGE_MAIN = "allowMergeMain";

    /**
     * 这个项目允不允许任务完成后自动把改动合并回默认分支。
     *
     * <p>默认 <b>true</b>，与 {@code ProjectService.executionPolicy} 的默认值一致：
     * 这个开关现在管的是交付之后由系统执行的快进合并（只 {@code --ff-only}、
     * 目标取项目配置的默认分支、合不进就一个字都不改），而不是放行 Agent 自己在
     * 会话里 {@code git merge}。默认关掉的话，每个任务都会记 SKIPPED、改完的代码
     * 永远留在任务分支上被回收掉 —— 那正是这次要修的问题本身。
     *
     * <p>读不到配置项（没配过）按默认 true；但**读配置这个过程本身报错**时仍然
     * 按 false 处理 —— 拿不准的时候不要动别人的仓库。
     */
    public boolean allowMergeMain(Long projectId) {
        if (projectId == null) {
            return false;
        }
        com.aihub.project.mapper.ProjectConfigMapper m = configMapperProvider == null
                ? null : configMapperProvider.getIfAvailable();
        if (m == null) {
            return true;
        }
        try {
            com.aihub.project.entity.ProjectConfig c = m.selectByKey(projectId, CONFIG_ALLOW_MERGE_MAIN);
            return c == null || c.asBoolean();
        } catch (RuntimeException e) {
            log.warn("读项目 {} 的 allow_merge_main 失败，按保守默认（不合并）处理：{}",
                    projectId, e.getMessage());
            return false;
        }
    }

    /**
     * 抓取工作区当前的全部改动。
     *
     * <p>分三步走，因为没有任何一条 git 命令能同时给出「清单 + 全文 + 行数」：
     * <ol>
     *   <li>{@code git add -A} 只是把改动纳入索引，<b>不提交</b>。不做这一步的话
     *       新文件（{@code ??}）不会出现在 {@code git diff} 里 —— 而 Agent 新建文件
     *       恰恰是最常见的情况，漏掉它等于报告里少了最关键的成果；</li>
     *   <li>{@code git diff --cached --name-status} 出清单；</li>
     *   <li>{@code git diff --cached} 出全文与 {@code --numstat} 出行数。</li>
     * </ol>
     *
     * <p>目录不存在、不是 git 仓库、git 报错都<b>不抛异常</b>：抓不到就该如实说
     * 「拿不到」，而不是让整个任务因为汇报环节失败。任务成败由编译测试判定，
     * 交付物是汇报，两者不能互相牵连。
     */
    public Changes collect(Path dir) {
        return collect(dir, null);
    }

    /**
     * 抓取工作区相对<b>任务基线</b>的全部改动。
     *
     * <p><b>为什么要传基线</b>（实测 TASK-10120 抓到的真事故）：Agent 有时会
     * 自己在任务工作区里 {@code git commit}。这时 {@code git status} 是干净的，
     * 只盯"索引里还没提交的东西"就会得到「改动文件 0 个」，任务明明改了三个文件
     * 却报了个空交付物 —— 而且 diff_stat 与任务日志里的「改动文件 3 个」直接打架。
     *
     * <p>所以改成：先 {@code merge-base HEAD <baseRef>} 求出分叉点（任务分支
     * 本来就是从默认分支切出来的，分叉点就是基线；即使默认分支后来被别人合并过，
     * 分叉点也不变），再 {@code git diff <基线>} —— 这样<b>已提交的和没提交的都算</b>。
     *
     * <p>{@code baseRef} 为空或解析不出来时退回只看索引的老行为：宁可少算，
     * 也不去猜一个可能错得离谱的基线（猜错了会把别人几百个文件算到这个任务头上）。
     */
    public Changes collect(Path dir, String baseRef) {
        if (dir == null || !Files.isDirectory(dir)) {
            return Changes.none("工作区目录不存在：" + dir);
        }
        Exec stage = git(dir, "add", "-A");
        if (stage.code() != 0) {
            return Changes.none("git add 失败：" + stage.out().trim());
        }
        String base = resolveBase(dir, baseRef);

        Exec list = base == null
                ? git(dir, "diff", "--cached", "--name-status")
                : git(dir, "diff", "--name-status", base);
        Exec numstat = base == null
                ? git(dir, "diff", "--cached", "--numstat")
                : git(dir, "diff", "--numstat", base);
        Exec full = base == null
                ? git(dir, "diff", "--cached", "--no-color")
                : git(dir, "diff", "--no-color", base);
        if (full.code() != 0) {
            return Changes.none("git diff 失败：" + full.out().trim());
        }

        String files = clip(list.code() == 0 ? list.out().trim() : "", MAX_LISTED_FILES);
        int added = 0;
        int deleted = 0;
        if (numstat.code() == 0) {
            for (String line : numstat.out().split("\n")) {
                String[] parts = line.trim().split("\\t");
                if (parts.length < 2) {
                    // 二进制文件的两个计数是 "-"，跳过而不是当成 0 或报错
                    continue;
                }
                added += parseIntSafe(parts[0]);
                deleted += parseIntSafe(parts[1]);
            }
        }

        String diff = full.out();
        boolean truncated = diff.length() > TaskDelivery.DIFF_MAX_CHARS;
        if (truncated) {
            diff = diff.substring(0, TaskDelivery.DIFF_MAX_CHARS)
                    + "\n\n…（diff 超过 " + TaskDelivery.DIFF_MAX_CHARS + " 字符，后面部分未保存）";
        }
        // note 的语义是「抓不到时的原因」，抓到了就必须留空。
        //
        // 这里曾经传的是 summarize(...) —— 那是"一句话改动统计"，本该只在
        // Changes.summaryText() 里算。结果每次成功抓取都带着一句"改动文件 1 个"，
        // 而 TaskDispatcher 看到 note 非空就打一条「交付物抓取不完整」的 WARN，
        // 于是正常任务也天天报不完整（实测 TASK-10121）。统计数字有它自己的
        // 字段，不该借道错误原因。
        return new Changes(files, diff, truncated, added, deleted, "");
    }

    /**
     * 求出任务基线：{@code merge-base HEAD <baseRef>}。
     *
     * <p>返回 null 表示"取不到基线"，调用方会退回只看索引 —— 这是刻意的降级，
     * 不是为了容错而容错：一个猜错的基线会让交付物里出现别人的改动。
     */
    private String resolveBase(Path dir, String baseRef) {
        if (baseRef == null || baseRef.isBlank()) {
            return null;
        }
        Exec mb = git(dir, "merge-base", "HEAD", baseRef);
        if (mb.code() == 0 && mb.out() != null && !mb.out().isBlank()) {
            return mb.out().trim().split("\n")[0].trim();
        }
        return null;
    }

    /** 当前 HEAD 的 sha；取不到返回 null。用来认"Agen 自己已经提交过"的情况。 */
    public String headSha(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        Exec rev = git(dir, "rev-parse", "HEAD");
        String sha = rev.code() == 0 ? rev.out().trim() : null;
        return sha == null || sha.isBlank() ? null : sha;
    }

    /**
     * 任务基线上还没有的提交 —— 也就是 Agent 自己提交的那几个。
     *
     * <p>为什么要单独查：Agent 自作主张 {@code git commit} 时，{@link #commitLocally}
     * 会因为"工作区没有改动"而返回 null，于是任务详情里"本地提交"一栏永远是空的，
     * 而仓库里明明有它的提交。这不是假数据缺失，是把已有的成果藏起来了。
     *
     * @param baseRef 基线（一般是项目默认分支）；为空返回空列表
     * @return 每个元素形如 {@code sha<TAB>提交说明}，新的在前
     */
    public List<String> commitsSince(Path dir, String baseRef) {
        String base = resolveBase(dir, baseRef);
        if (base == null) {
            return List.of();
        }
        Exec log = git(dir, "log", "--format=%H\t%s", base + "..HEAD");
        if (log.code() != 0 || log.out() == null || log.out().isBlank()) {
            return List.of();
        }
        return log.out().lines().map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * 在任务工作区留一个本地提交。
     *
     * <p>只在<b>项目配置允许</b>时由调用方调进来 —— 这个类不自己判断策略，
     * 因为策略在 {@code hub_project_config} 里、属于项目模块的知识。
     *
     * <p>没有改动时不提交（{@code git commit} 会以 non-zero 退出并说
     * "nothing to commit"，那是正常情况，不是失败）。
     *
     * @return 提交 sha；没有提交或失败返回 null（调用方据此记 null，不编造）
     */
    public Commit commitLocally(Path dir, String message) {
        if (dir == null || !Files.isDirectory(dir)) {
            return Commit.none("工作区目录不存在");
        }
        Exec status = git(dir, "status", "--porcelain");
        if (status.code() == 0 && status.out().isBlank()) {
            return Commit.none("工作区没有改动，不需要提交");
        }
        Exec add = git(dir, "add", "-A");
        if (add.code() != 0) {
            return Commit.none("git add 失败：" + add.out().trim());
        }
        // -c user.name/email：worktree 继承主仓库配置，但全新环境里可能一个都没配，
        // 那样 git commit 会直接失败并提示 "Please tell me who you are"。
        // 用 -c 临时指定而不是写入仓库配置：不该在别人的仓库里留我们的身份。
        Exec commit = git(dir,
                "-c", "user.name=AI Development Hub",
                "-c", "user.email=hub@localhost",
                "commit", "-q", "-m", message);
        if (commit.code() != 0) {
            return Commit.none("git commit 失败：" + commit.out().trim());
        }
        Exec rev = git(dir, "rev-parse", "HEAD");
        String sha = rev.code() == 0 ? rev.out().trim() : null;
        if (sha == null || sha.isBlank()) {
            return Commit.none("提交成功但取不到 sha");
        }
        log.info("已在任务工作区提交 {}：{}", sha.substring(0, Math.min(8, sha.length())), message);
        return new Commit(sha, message);
    }

    /**
     * 落库（一个任务一行，重试覆盖）。
     *
     * <p>覆盖而不是追加：交付物的语义是"这次的结果"。若追加，用户会看到
     * 三次重试的三份 diff 混在一起，反而不知道哪份是有效的。
     */
    public TaskDelivery save(HubTask task, Changes changes, Commit commit) {
        if (task == null || task.getId() == null) {
            return null;
        }
        TaskDelivery exist = deliveryMapper.selectByTask(task.getId());
        TaskDelivery d = exist == null ? new TaskDelivery() : exist;
        d.setTaskId(task.getId());
        d.setTaskNo(task.getTaskNo());
        if (changes != null) {
            d.setChangedFiles(changes.files());
            d.setDiffContent(changes.diff());
            d.setDiffTruncated(changes.truncated() ? 1 : 0);
            d.setAddedLines(changes.addedLines());
            d.setDeletedLines(changes.deletedLines());
        }
        if (commit != null && commit.sha() != null) {
            d.setCommitSha(commit.sha());
            d.setCommitMessage(truncate(commit.message(), 500));
            d.setCommittedAt(java.time.LocalDateTime.now());
        }
        if (d.getId() == null) {
            deliveryMapper.insert(d);
        } else {
            // updateById 会跳过 null：没有提交时 commit_sha 保持上一次的值，
            // 这一行为是刻意的 —— 第二次执行没改动，不代表第一次的成果没了。
            deliveryMapper.updateById(d);
        }
        return d;
    }

    /** 按任务读交付物（不含 diff 全文）。 */
    public TaskDelivery of(Long taskId) {
        return taskId == null ? null : deliveryMapper.selectByTask(taskId);
    }

    /** 按任务读 diff 全文。 */
    public String diffOf(Long taskId) {
        return taskId == null ? null : deliveryMapper.selectDiff(taskId);
    }

    // ---------------------------------------------------------------- 内部

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            // 二进制文件的 numstat 是 "-"，不是错误
            return 0;
        }
    }

    private static String clip(String s, int maxLines) {
        if (s == null) {
            return null;
        }
        String[] lines = s.split("\n");
        if (lines.length <= maxLines) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLines; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append("…（还有 ").append(lines.length - maxLines).append(" 个文件未列出）");
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 一条 git 命令的结果。stderr 合并进 out —— 排查时两股流分开看没有意义。 */
    private record Exec(int code, String out) {
    }

    private Exec git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
            pb.redirectErrorStream(true);
            // 非交互：git 偶发会尝试读 stdin 要凭据，会把进程挂住
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Exec(-1, "git 命令超时（" + GIT_TIMEOUT_SECONDS + " 秒）");
            }
            return new Exec(p.exitValue(), out);
        } catch (IOException e) {
            return new Exec(-1, "执行 git 失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Exec(-1, "执行 git 被中断");
        }
    }

    /**
     * 一次改动抓取的结果。
     *
     * @param files     改动清单（每行「状态 + 路径」）
     * @param diff      diff 全文（可能被截断）
     * @param truncated diff 是否被截断
     * @param note      抓不到时的原因；正常为空串
     */
    public record Changes(String files, String diff, boolean truncated,
                          int addedLines, int deletedLines, String note) {

        static Changes none(String note) {
            return new Changes(null, null, false, 0, 0, note);
        }

        /** 有没有真的抓到改动。 */
        public boolean hasChanges() {
            return files != null && !files.isBlank();
        }

        /**
         * 一句话的改动统计，直接显示在任务详情页与微信汇报里。
         *
         * <p>刻意把增删行数带上：只写「改动文件 3 个」时，一个"新建空文件"
         * 和一个"重写整个类"看起来完全一样。
         */
        public String summaryText() {
            int n = files == null || files.isBlank() ? 0 : files.split("\n").length;
            if (n == 0) {
                // 零改动时不带 (+0/-0)：那只会让"什么都没做"看起来像有一组统计数字。
                return "改动文件 0 个";
            }
            return "改动文件 " + n + " 个（+" + addedLines + "/-" + deletedLines + "）";
        }
    }

    /** 一次本地提交的结果。sha 为 null 表示没提交。 */
    public record Commit(String sha, String message) {

        static Commit none(String message) {
            return new Commit(null, message);
        }

        public boolean committed() {
            return sha != null && !sha.isBlank();
        }
    }
}
