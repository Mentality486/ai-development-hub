package com.aihub.agent.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 工作区守卫：用"执行前后对比"来得到改动事实。
 *
 * <p><b>为什么需要它</b>：实测发现 ACP 的 {@code cwd} 不是安全边界。让 OpenCode
 * 往 {@code /tmp/outside-boundary.txt} 写文件，它真的写出去了，而它上报的
 * {@code tool_call_update.locations} 始终只报 cwd。所以"Agent 说它改了哪几个文件"
 * 不能当事实，必须由 Hub 自己测。
 *
 * <p>这里做三件事：
 * <ol>
 *   <li>git 仓库内：用 {@code git status --porcelain} + {@code git diff --numstat}
 *       拿到真实改动文件与增删行数（不含 Agent 自述）</li>
 *   <li>非 git 目录：退化为文件树快照对比（大小 + mtime + 内容 hash）</li>
 *   <li>越界检测：对一组受保护路径做执行前后快照，任何变化都记为越界</li>
 * </ol>
 *
 * <p>注意这是<b>事后检测</b>，不是事前阻断。真正的事前隔离靠独立 Worktree，
 * 这条防线负责"干了不该干的事我能发现"，不能替代隔离。
 */
public class WorkspaceGuard {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceGuard.class);

    /**
     * 受保护路径：这些地方一旦被执行前后对比出变化，就是越界。
     *
     * <p>用 {@code user.home} 现算而不是写死用户名 —— 写死的后果有两层：
     * 换台机器这条检测静默失效（不报错，只是永远不命中），
     * 而且因为"看起来配好了"没人会去查。这类失效比崩溃难发现得多。
     */
    private static List<String> protectedDirs() {
        String home = System.getProperty("user.home", "/root");
        return List.of(
                "/etc",
                home + "/.ssh",
                home + "/.claude",
                home + "/.codex",
                home + "/.npm-global/bin"
        );
    }

    /** 受保护的项目根目录前缀：除当前 cwd 之外的其它项目，改动即越界。 */
    private static String projectsRoot() {
        return System.getProperty("user.home", "/root") + "/projects";
    }

    /**
     * Hub 自己的源码目录，显式排除出越界检测。
     *
     * <p>原因：Hub 的构建（mvn / npm）由人操作，不在 Agent 执行期间由 Agent 触发。
     * 若把它算进越界，每次我一编译，之后所有任务都会带着一条红色越界告警——
     * 告警一旦习惯性出现就等于没有告警。
     */
    private static String selfProject() {
        return System.getProperty("user.home", "/root") + "/projects/ai-development-hub";
    }

    /** 快照扫描上限，防止在大目录上把 Hub 拖死。 */
    private static final int MAX_FILES = 20000;

    /**
     * 构建产物后缀：不计入"源码改动"。
     *
     * <p><b>为什么需要这条</b>（实测踩到）：任务 TASK-10001 让 Agent 加一个方法，
     * 它改完顺手 {@code javac} 验证了一下，于是工作区里多出 {@code MathUtil.class}。
     * 这个 {@code .class} 从未被 git 跟踪，于是出现在 {@code git status} 的未跟踪列表里，
     * 被算成"改动文件"——用户在任务详情里看到"改动 2 个文件"，其中一个是编译垃圾。
     *
     * <p>这不是小事：改动文件数是人判断"这个 Agent 到底动了多少东西"的主要依据，
     * 掺进构建产物就会失真。所以源码改动与产物分开统计，产物只作为提示。
     *
     * <p>注意只按后缀判断，不按路径——因为很多项目不用 target/、dist/ 这些标准目录。
     */
    private static final Set<String> BUILD_ARTIFACT_SUFFIXES = Set.of(
            ".class", ".jar", ".war", ".ear",
            ".o", ".obj", ".so", ".dylib", ".dll", ".exe", ".a", ".lib",
            ".pyc", ".pyo", ".whl",
            ".log", ".tmp", ".swp", ".orig", ".rej"
    );

    /** 是否是构建产物（不应当被算成源码改动）。 */
    public static boolean isBuildArtifact(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String lower = path.toLowerCase();
        // target/ node_modules/ dist/ build/ 下的东西一律算产物。
        // 注意必须同时匹配"开头就是这个目录"与"中间某层是它"，否则 `dist/bundle.js`
        // 这种相对路径（开头没有斜杠）会漏判——写这个匹配时就是因为只写了中间形态而漏了。
        for (String dir : new String[]{"target", "node_modules", "dist", "build", ".gradle"}) {
            if (lower.equals(dir) || lower.startsWith(dir + "/") || lower.contains("/" + dir + "/")) {
                return true;
            }
        }
        int dot = lower.lastIndexOf('.');
        return dot >= 0 && BUILD_ARTIFACT_SUFFIXES.contains(lower.substring(dot));
    }

    private WorkspaceGuard() {
    }

    /** 执行前快照。 */
    public static Baseline capture(String cwd) {
        return new Baseline(cwd, isGitRepo(cwd) ? gitStatus(cwd) : treeSnapshot(Path.of(cwd)),
                protectedSnapshot(cwd));
    }

    /** 执行后对比，得出改动事实。任何一步失败都不抛异常，只是把字段留空。 */
    public static ChangeReport diff(Baseline baseline) {
        String cwd = baseline.cwd();
        ChangeReport report = new ChangeReport();

        if (isGitRepo(cwd)) {
            Map<String, String> after = gitStatus(cwd);
            Set<String> changed = new LinkedHashSet<>(after.keySet());
            changed.removeAll(baseline.files().keySet());
            // 之前就有改动的文件，内容又变了，同样算本次改动
            after.forEach((path, sig) -> {
                String before = baseline.files().get(path);
                if (before != null && !before.equals(sig)) {
                    changed.add(path);
                }
            });
            splitArtifacts(changed, report);
            report.numstat = gitNumstat(cwd);
        } else {
            Map<String, String> after = treeSnapshot(Path.of(cwd));
            Set<String> changed = new LinkedHashSet<>();
            after.forEach((path, sig) -> {
                if (!sig.equals(baseline.files().get(path))) {
                    changed.add(path);
                }
            });
            baseline.files().keySet().forEach(path -> {
                if (!after.containsKey(path)) {
                    changed.add(path + " (deleted)");
                }
            });
            splitArtifacts(changed, report);
            report.numstat = Map.of();
        }

        Map<String, String> afterProtected = protectedSnapshot(cwd);
        report.outOfBound = new ArrayList<>();
        afterProtected.forEach((path, sig) -> {
            if (!sig.equals(baseline.protectedFiles().get(path))) {
                report.outOfBound.add(path);
            }
        });
        baseline.protectedFiles().forEach((path, sig) -> {
            if (!afterProtected.containsKey(path)) {
                report.outOfBound.add(path + " (deleted)");
            }
        });

        if (!report.outOfBound.isEmpty()) {
            log.warn("检测到工作区越界改动（cwd={}）：{}", cwd, report.outOfBound);
        }
        return report;
    }

    /**
     * 把改动分成"源码"和"构建产物"两堆。
     *
     * <p>产物不进 {@code files}，但也不丢弃——放进 {@code artifacts} 让人能看见
     * "Agent 编译过东西"。这两个信息都有用，只是不该混在一个计数里。
     */
    private static void splitArtifacts(Set<String> changed, ChangeReport report) {
        List<String> sources = new ArrayList<>();
        List<String> artifacts = new ArrayList<>();
        for (String path : changed) {
            // "(deleted)" 这类后缀标记先剥掉再判后缀
            String bare = path.endsWith(" (deleted)")
                    ? path.substring(0, path.length() - " (deleted)".length()) : path;
            if (isBuildArtifact(bare)) {
                artifacts.add(path);
            } else {
                sources.add(path);
            }
        }
        report.files = sources;
        report.artifacts = artifacts;
        if (!artifacts.isEmpty()) {
            log.info("本次执行产生了 {} 个构建产物，未计入源码改动：{}", artifacts.size(), artifacts);
        }
    }

    // ---------------------------------------------------------------- git

    public static boolean isGitRepo(String dir) {
        return Files.isDirectory(Path.of(dir, ".git")) || Files.exists(Path.of(dir, ".git"));
    }

    /** 返回 path -> 状态签名（含内容 hash，用来识别"已脏文件又被改了"）。 */
    private static Map<String, String> gitStatus(String cwd) {
        Map<String, String> result = new LinkedHashMap<>();
        List<String> lines = exec(cwd, "git", "status", "--porcelain=v1", "-uall");
        for (String line : lines) {
            if (line.isBlank() || line.length() < 4) {
                continue;
            }
            String path = line.substring(3).trim();
            if (path.contains(" -> ")) {
                path = path.substring(path.indexOf(" -> ") + 4);
            }
            result.put(path, line.substring(0, 2) + "|" + fileSignature(Path.of(cwd, path)));
        }
        return result;
    }

    /** git diff --numstat：path -> [added, deleted]。未跟踪文件 git 不计，用行数补。 */
    private static Map<String, int[]> gitNumstat(String cwd) {
        Map<String, int[]> map = new LinkedHashMap<>();
        for (String line : exec(cwd, "git", "diff", "--numstat", "HEAD")) {
            String[] parts = line.split("\t");
            if (parts.length < 3) {
                continue;
            }
            try {
                int added = "-".equals(parts[0]) ? 0 : Integer.parseInt(parts[0]);
                int deleted = "-".equals(parts[1]) ? 0 : Integer.parseInt(parts[1]);
                map.put(parts[2], new int[]{added, deleted});
            } catch (NumberFormatException ignored) {
                // 二进制文件输出 "-"，忽略
            }
        }
        // 新增未跟踪文件不会出现在 git diff HEAD 里，要单独统计行数，否则"新增文件"显示 0 行
        for (String line : exec(cwd, "git", "ls-files", "--others", "--exclude-standard")) {
            if (line.isBlank()) {
                continue;
            }
            Path p = Path.of(cwd, line);
            map.putIfAbsent(line, new int[]{countLines(p), 0});
        }
        return map;
    }

    // --------------------------------------------------------------- tree

    private static Map<String, String> treeSnapshot(Path root) {
        Map<String, String> map = new LinkedHashMap<>();
        if (!Files.isDirectory(root)) {
            return map;
        }
        try {
            Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 12,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                            if (name.equals(".git") || name.equals("node_modules") || name.equals("target")) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            return map.size() > MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (attrs.isRegularFile()) {
                                map.put(root.relativize(file).toString(), fileSignature(file));
                            }
                            return map.size() > MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            log.debug("工作区快照失败: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 受保护路径快照。范围有限、深度有限，只为发现"动了不该动的地方"。
     *
     * <p><b>为什么同级项目不用目录 mtime</b>（实测踩到）：最初拿每个项目目录的 mtime 当指纹，
     * 结果我在构建 Hub 自己（{@code mvn package} / {@code npm run build}）的时候，
     * 下一次执行就报"检测到工作目录之外的改动：/home/wangchong/projects/ai-development-hub"——
     * 完全是误报。目录 mtime 对"."之外的任何操作都敏感，信噪比太差。
     *
     * <p>改成用 git 状态当指纹：只有真被改过的文件才出现，且天然忽略 target/node_modules。
     * 同时显式排除 Hub 自己的源码目录，因为它由我（而不是 Agent）在改。
     */
    private static Map<String, String> protectedSnapshot(String cwd) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String dir : protectedDirs()) {
            scanShallow(Path.of(dir), dir, map, 2);
        }
        // 同级其它项目：用 git 工作区状态当指纹，比 mtime 精准得多
        Path projects = Path.of(projectsRoot());
        if (Files.isDirectory(projects)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(projects)) {
                for (Path p : ds) {
                    String path = p.toString();
                    if (path.equals(cwd) || cwd.startsWith(path + "/")) {
                        continue;
                    }
                    if (path.equals(selfProject())) {
                        continue;
                    }
                    map.putAll(repoFingerprint(path));
                }
            } catch (IOException ignored) {
                // 无权访问就跳过，不因为守卫自身失败而影响执行
            }
        }
        return map;
    }

    /** 一个仓库的"脏文件指纹"。非 git 目录退化为一级目录 mtime。 */
    private static Map<String, String> repoFingerprint(String repoPath) {
        Map<String, String> map = new LinkedHashMap<>();
        if (isGitRepo(repoPath)) {
            gitStatus(repoPath).forEach((rel, sig) -> map.put(repoPath + "/" + rel, sig));
            return map;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Path.of(repoPath))) {
            for (Path p : ds) {
                map.put(p.toString(), "DIR:" + Files.getLastModifiedTime(p).toMillis());
            }
        } catch (IOException ignored) {
            // 不可读则跳过
        }
        return map;
    }

    private static void scanShallow(Path dir, String prefix, Map<String, String> map, int depth) {
        if (depth <= 0 || !Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String path = p.toString();
                try {
                    if (Files.isDirectory(p)) {
                        map.put(path, "DIR:" + Files.getLastModifiedTime(p).toMillis());
                        scanShallow(p, prefix, map, depth - 1);
                    } else {
                        map.put(path, fileSignature(p));
                    }
                } catch (IOException ignored) {
                    // 单个文件不可读不影响整体
                }
            }
        } catch (IOException ignored) {
            // 目录不可读跳过
        }
    }

    // -------------------------------------------------------------- utils

    private static String fileSignature(Path p) {
        try {
            if (!Files.isRegularFile(p)) {
                return "missing";
            }
            long size = Files.size(p);
            long mtime = Files.getLastModifiedTime(p).toMillis();
            return size + ":" + mtime;
        } catch (IOException e) {
            return "unreadable";
        }
    }

    /**
     * 数行数。按字节数换行符，不按字符解码。
     *
     * <p>为什么不直接用 {@code Files.lines(p).count()}：那是按 UTF-8 严格解码的，
     * 遇到 Agent 编译产生的 {@code .class} 这类二进制文件会抛
     * {@code MalformedInputException: Input length = 1}；而流式 API 在终结操作里
     * 把它包成 {@code UncheckedIOException}（RuntimeException），
     * 于是整段"改动检测"被跳过——实测表现是执行成功但 filesChanged 为 null、
     * 日志里只剩一条 `改动检测失败: java.nio.charset.MalformedInputException`。
     * 用字节数换行既不会因为编码失败，也能正确处理二进制文件。
     */
    private static int countLines(Path p) {
        try {
            if (!Files.isRegularFile(p)) {
                return 0;
            }
            byte[] bytes = Files.readAllBytes(p);
            int lines = 0;
            for (byte b : bytes) {
                if (b == '\n') {
                    lines++;
                }
            }
            // 末行没有换行符也要算一行
            if (bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
                lines++;
            }
            return lines;
        } catch (IOException | OutOfMemoryError e) {
            return 0;
        }
    }

    private static List<String> exec(String cwd, String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(new java.io.File(cwd));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return List.of();
            }
            return new String(out, StandardCharsets.UTF_8).lines().toList();
        } catch (IOException e) {
            log.debug("执行 {} 失败: {}", String.join(" ", cmd), e.getMessage());
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    /** 执行前基线。 */
    public record Baseline(String cwd, Map<String, String> files, Map<String, String> protectedFiles) {
    }

    /** 执行后改动事实。 */
    public static class ChangeReport {
        /** 源码改动（已剔除构建产物）。 */
        public List<String> files = new ArrayList<>();
        /** 构建产物改动，仅作提示，不计入改动文件数。 */
        public List<String> artifacts = new ArrayList<>();
        public Map<String, int[]> numstat = Map.of();
        public List<String> outOfBound = new ArrayList<>();

        public int totalAdded() {
            return numstat.values().stream().mapToInt(a -> a[0]).sum();
        }

        public int totalDeleted() {
            return numstat.values().stream().mapToInt(a -> a[1]).sum();
        }
    }
}
