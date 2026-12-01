package com.aihub.agent.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WorkspaceGuard 的行为测试。
 *
 * <p>这层守卫的价值全在"误报率"上：漏报只是少一层兜底，误报会让真正的越界告警被无视。
 * 所以这里既测"改动能被发现"，也测"没改就绝不报警"。
 */
class WorkspaceGuardTest {

    private Path tmp;
    private Path repo;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        tmp = Files.createTempDirectory("wg-test-");
        repo = tmp.resolve("repo");
        Files.createDirectories(repo);
        Files.writeString(repo.resolve("App.java"), "class App {}\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            try (Stream<Path> walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 清理失败不影响测试结论
                    }
                });
            }
        }
    }

    private void git(String... args) throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd).directory(repo.toFile())
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
    }

    @Test
    @DisplayName("非 git 目录：写入新文件能被检出")
    void detectsNewFileInPlainDirectory() throws IOException {
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Files.writeString(plain.resolve("a.txt"), "one\n");

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(plain.toString());
        Files.writeString(plain.resolve("b.txt"), "two\n");

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.contains("b.txt"), "新增文件应在改动列表里，实际=" + report.files);
    }

    @Test
    @DisplayName("非 git 目录：改内容能被检出，删文件也能被检出")
    void detectsModifyAndDeleteInPlainDirectory() throws IOException {
        Path plain = Files.createDirectories(tmp.resolve("plain2"));
        Files.writeString(plain.resolve("a.txt"), "one\n");
        Files.writeString(plain.resolve("gone.txt"), "bye\n");

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(plain.toString());
        Files.writeString(plain.resolve("a.txt"), "one changed\n");
        Files.delete(plain.resolve("gone.txt"));

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.contains("a.txt"), "内容变化应被检出，实际=" + report.files);
        assertTrue(report.files.stream().anyMatch(f -> f.startsWith("gone.txt")),
                "删除应被检出，实际=" + report.files);
    }

    @Test
    @DisplayName("git 仓库：跟踪文件的修改能被检出并给出增删行数")
    void detectsTrackedChangeInGitRepo() throws IOException, InterruptedException {
        git("init", "-q");
        git("config", "user.email", "t@example.com");
        git("config", "user.name", "T");
        git("add", ".");
        git("commit", "-qm", "init");

        assertTrue(WorkspaceGuard.isGitRepo(repo.toString()));

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(repo.toString());
        Files.writeString(repo.resolve("App.java"), "class App {\n  int x;\n}\n");

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.contains("App.java"), "修改应被检出，实际=" + report.files);
        int[] stat = report.numstat.get("App.java");
        assertTrue(stat != null && stat[0] > 0, "应统计到新增行，实际=" + report.numstat);
    }

    @Test
    @DisplayName("git 仓库：新增未跟踪文件能被检出")
    void detectsUntrackedFileInGitRepo() throws IOException, InterruptedException {
        git("init", "-q");
        git("config", "user.email", "t@example.com");
        git("config", "user.name", "T");
        git("add", ".");
        git("commit", "-qm", "init");

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(repo.toString());
        Files.writeString(repo.resolve("New.java"), "class New {}\n");

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.contains("New.java"), "新增未跟踪文件应被检出，实际=" + report.files);
    }

    @Test
    @DisplayName("什么都没改时不得报越界——守卫误报等于没有守卫")
    void reportsNoOutOfBoundWhenNothingTouched() {
        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(repo.toString());

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.isEmpty(), "不该有改动，实际=" + report.files);
        assertTrue(report.outOfBound.isEmpty(), "不该报越界，实际=" + report.outOfBound);
        assertEquals(0, report.totalAdded());
        assertEquals(0, report.totalDeleted());
    }

    @Test
    @DisplayName("Hub 自己的源码目录不算受保护路径（否则自己一编译就误报）")
    void selfProjectIsNotTreatedAsBoundary() throws IOException {
        // 拿一个在 projects 下、但不是 Hub 的临时目录当 cwd，验证它自己不会被算进越界
        Path sibling = Files.createDirectories(tmp.resolve("sibling"));
        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(sibling.toString());
        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertFalse(report.outOfBound.contains(sibling.toString()),
                "cwd 自身不应被视为越界，实际=" + report.outOfBound);
    }

    @Test
    @DisplayName("二进制文件不得让整个改动检测失效 —— Agent 编译出来的 .class 就是二进制")
    void survivesBinaryFiles() throws IOException, InterruptedException {
        // 实测事故：Agent 用 javac 试编译，工作区多出 A.class。
        // 当时 countLines 走 Files.lines() 严格 UTF-8 解码，抛
        // MalformedInputException: Input length = 1，被包成 UncheckedIOException，
        // 于是整段改动检测被跳过：执行显示 SUCCESS，filesChanged 却是 null。
        git("init", "-q");
        git("config", "user.email", "t@example.com");
        git("config", "user.name", "T");
        git("add", ".");
        git("commit", "-qm", "init");

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(repo.toString());

        // 一个含 0x00/0xFF 的伪 .class
        Files.write(repo.resolve("App.class"), new byte[]{0x00, (byte) 0xFF, (byte) 0xCA, 0x0A, 0x00});

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        // 关键断言：检测没有整体失效（.class 现在归入 artifacts，见下一个测试）
        assertFalse(report.artifacts.isEmpty(), "二进制产物应被检出，实际 files=" + report.files
                + " artifacts=" + report.artifacts);
    }

    @Test
    @DisplayName("构建产物不算源码改动 —— 否则'改动 2 个文件'里混着编译垃圾")
    void buildArtifactsAreNotCountedAsSourceChanges() throws IOException, InterruptedException {
        // 实测事故：TASK-10001 让 Agent 加一个方法，它顺手 javac 了一下，
        // 工作区多出 MathUtil.class，于是任务详情显示"改动 2 个文件"——
        // 其中一个是编译产物。改动文件数是人判断"动了多少东西"的主要依据，不能掺水。
        git("init", "-q");
        git("config", "user.email", "t@example.com");
        git("config", "user.name", "T");
        git("add", ".");
        git("commit", "-qm", "init");

        WorkspaceGuard.Baseline baseline = WorkspaceGuard.capture(repo.toString());

        Files.writeString(repo.resolve("App.java"), "class App { void m() {} }\n");
        Files.write(repo.resolve("App.class"), new byte[]{(byte) 0xCA, (byte) 0xFE, 0x0A});

        WorkspaceGuard.ChangeReport report = WorkspaceGuard.diff(baseline);

        assertTrue(report.files.contains("App.java"), "源码改动必须计入，实际=" + report.files);
        assertFalse(report.files.contains("App.class"), "编译产物不该算源码改动，实际=" + report.files);
        assertTrue(report.artifacts.contains("App.class"), "编译产物应单独记录，实际=" + report.artifacts);
        assertEquals(1, report.files.size(), "源码改动应只数 1 个，实际=" + report.files);
    }

    @Test
    @DisplayName("构建产物后缀识别：目标目录与非源码后缀")
    void detectsBuildArtifacts() {
        assertTrue(WorkspaceGuard.isBuildArtifact("App.class"));
        assertTrue(WorkspaceGuard.isBuildArtifact("lib/x.jar"));
        assertTrue(WorkspaceGuard.isBuildArtifact("module/target/classes/App.class"));
        assertTrue(WorkspaceGuard.isBuildArtifact("web/node_modules/foo/index.js"));
        assertTrue(WorkspaceGuard.isBuildArtifact("dist/bundle.js"));
        assertFalse(WorkspaceGuard.isBuildArtifact("src/main/java/App.java"));
        assertFalse(WorkspaceGuard.isBuildArtifact("README.md"));
        assertFalse(WorkspaceGuard.isBuildArtifact("pom.xml"));
        assertFalse(WorkspaceGuard.isBuildArtifact(null));
    }
}
