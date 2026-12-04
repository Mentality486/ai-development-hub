package com.aihub.task.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 工作流引擎的选择与执行。
 *
 * <p>这组测试盯的是"行为等价"：拆分之前写死在 {@code TaskDispatcher.verify()} 里的
 * 判断，拆分之后必须一条不差。所以用假 runner 记录下真实会执行的命令去断言，
 * 而不是只断言"没抛异常"——后者在命令写错（比如 mvn 少个 -q）时照样通过。
 */
class WorkflowEngineTest {

    /** 记录调用并按预设返回结果的假执行器。 */
    private static final class FakeRunner implements CommandRunner {
        final List<String> invoked = new ArrayList<>();
        final Map<String, Result> preset = new ConcurrentHashMap<>();
        Result fallback = new Result(0, "");

        @Override
        public Result run(Path dir, List<String> command, int timeoutSeconds) {
            String cmd = String.join(" ", command);
            invoked.add(cmd);
            return preset.getOrDefault(cmd, fallback);
        }
    }

    private static WorkflowContext ctx(Path workDir, Path repoRoot,
                                       List<String> build, List<String> test) {
        return new WorkflowContext("TASK-1", 1L, "CODE_CHANGE", repoRoot, workDir, build, test);
    }

    // ---------- 选择逻辑 ----------

    @Test
    @DisplayName("有 pom.xml 时选 Maven 引擎")
    void picksMavenWhenPomPresent(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        WorkflowRegistry reg = new WorkflowRegistry(
                List.of(new FallbackWorkflowEngine(), new MavenWorkflowEngine(), new NodeWorkflowEngine()));

        Optional<WorkflowEngine> e = reg.select(ctx(dir, dir, null, null));

        assertTrue(e.isPresent());
        assertEquals("maven", e.get().name());
    }

    @Test
    @DisplayName("只有 package.json 时选 Node 引擎")
    void picksNodeWhenOnlyPackageJson(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("package.json"), "{}");
        WorkflowRegistry reg = new WorkflowRegistry(
                List.of(new FallbackWorkflowEngine(), new MavenWorkflowEngine(), new NodeWorkflowEngine()));

        assertEquals("node", reg.select(ctx(dir, dir, null, null)).orElseThrow().name());
    }

    @Test
    @DisplayName("两者都没有时落到兜底引擎，而不是没有引擎")
    void fallsBackWhenNothingRecognizable(@TempDir Path dir) {
        WorkflowRegistry reg = new WorkflowRegistry(
                List.of(new FallbackWorkflowEngine(), new MavenWorkflowEngine(), new NodeWorkflowEngine()));

        // 兜底引擎恒 supports，所以 select 一定有值。
        // 若哪天有人给兜底引擎加了条件，这里会红——那正是我们想知道的。
        assertEquals("fallback", reg.select(ctx(dir, dir, null, null)).orElseThrow().name());
    }

    @Test
    @DisplayName("前后端同仓时 Maven 优先于 Node")
    void mavenWinsOverNodeInMixedRepo(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        Files.writeString(dir.resolve("package.json"), "{}");
        WorkflowRegistry reg = new WorkflowRegistry(List.of(new MavenWorkflowEngine(), new NodeWorkflowEngine()));

        assertEquals("maven", reg.select(ctx(dir, dir, null, null)).orElseThrow().name());
    }

    @Test
    @DisplayName("配了构建命令时按 Maven 处理，哪怕目录里什么都没有")
    void configuredBuildAloneSelectsMaven(@TempDir Path dir) {
        WorkflowRegistry reg = new WorkflowRegistry(List.of(new MavenWorkflowEngine(), new FallbackWorkflowEngine()));

        // 用户既然显式配了构建命令，说明他知道这个项目怎么构建，不该再猜目录结构。
        assertEquals("maven",
                reg.select(ctx(dir, dir, List.of("bash", "-lc", "./gradlew build"), null)).orElseThrow().name());
    }

    @Test
    @DisplayName("引擎顺序与注册顺序无关，只看优先级")
    void orderIsByPriorityNotRegistration(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        // 故意倒着注册：兜底在前、Maven 在后
        WorkflowRegistry reg = new WorkflowRegistry(
                List.of(new FallbackWorkflowEngine(), new MavenWorkflowEngine()));

        assertEquals("maven", reg.select(ctx(dir, dir, null, null)).orElseThrow().name());
        // all() 也必须排好序，接口展示依赖它
        assertEquals(List.of("maven", "fallback"),
                reg.all().stream().map(WorkflowEngine::name).toList());
    }

    @Test
    @DisplayName("一个引擎的 supports 抛异常不影响后面的引擎")
    void brokenEngineDoesNotBlockSelection(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        WorkflowEngine broken = new WorkflowEngine() {
            @Override
            public String name() {
                return "broken";
            }

            @Override
            public String displayName() {
                return "坏引擎";
            }

            @Override
            public int priority() {
                return 1;
            }

            @Override
            public boolean supports(WorkflowContext c) {
                throw new IllegalStateException("故意炸");
            }

            @Override
            public VerifyResult verify(WorkflowContext c, CommandRunner r) {
                throw new IllegalStateException("不该被调用");
            }
        };
        WorkflowRegistry reg = new WorkflowRegistry(List.of(broken, new MavenWorkflowEngine()));

        assertEquals("maven", reg.select(ctx(dir, dir, null, null)).orElseThrow().name());
    }

    // ---------- Maven 引擎 ----------

    @Test
    @DisplayName("Maven 编译失败 → build=FAILED，且不跑测试")
    void mavenBuildFailureStopsBeforeTest(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        FakeRunner runner = new FakeRunner();
        runner.preset.put("mvn -q -DskipTests compile", new CommandRunner.Result(1, "编译错误：缺少分号"));

        VerifyResult r = new MavenWorkflowEngine().verify(ctx(dir, dir, null, null), runner);

        assertEquals(VerifyResult.FAILED, r.build());
        assertEquals(VerifyResult.SKIPPED, r.test());
        assertTrue(r.detail().contains("缺少分号"), "失败详情要带上真正的报错，否则用户只能自己去翻日志");
        // 编译都没过就不该跑测试：跑了也是白跑，还会掩盖编译错误
        assertFalse(runner.invoked.contains("mvn -q test"), "编译失败后不该再跑测试");
    }

    @Test
    @DisplayName("Maven 编译通过测试失败 → build=SUCCESS 但 test=FAILED")
    void mavenTestFailureIsReportedNotHidden(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        FakeRunner runner = new FakeRunner();
        runner.preset.put("mvn -q test", new CommandRunner.Result(1, "Tests run: 3, Failures: 1"));

        VerifyResult r = new MavenWorkflowEngine().verify(ctx(dir, dir, null, null), runner);

        // 编译通过但测试红：如实记 test=FAILED，调度器据此判任务失败。
        // 这里守的是引擎"如实报"，不是"放行"——放行会得到一个带着红测试的
        // 成功任务，成功率统计从此是假的。
        assertEquals(VerifyResult.SUCCESS, r.build());
        assertEquals(VerifyResult.FAILED, r.test());
        assertTrue(r.summary().contains("测试失败"));
    }

    @Test
    @DisplayName("Maven 全通过")
    void mavenAllGreen(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        FakeRunner runner = new FakeRunner();

        VerifyResult r = new MavenWorkflowEngine().verify(ctx(dir, dir, null, null), runner);

        assertEquals(VerifyResult.SUCCESS, r.build());
        assertEquals(VerifyResult.SUCCESS, r.test());
        assertEquals(List.of("mvn -q -DskipTests compile", "mvn -q test"), runner.invoked);
    }

    @Test
    @DisplayName("项目配置的构建命令优先于默认命令")
    void configuredCommandsWinOverDefaults(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        FakeRunner runner = new FakeRunner();
        List<String> custom = List.of("/bin/bash", "-lc", "mvn -Pprod -DskipTests compile");

        new MavenWorkflowEngine().verify(ctx(dir, dir, custom, null), runner);

        // 项目可能有特殊 Profile，猜出来的默认命令会直接失败。
        // 断言用完整命令行（含 bash -lc 包装）：项目配的命令串是人写的整句，
        // 必须交给 shell 解析，而这条包装是"能用"的前提，不该被改掉。
        assertEquals(List.of("/bin/bash -lc mvn -Pprod -DskipTests compile", "mvn -q test"),
                runner.invoked);
    }

    // ---------- Node 引擎 ----------

    @Test
    @DisplayName("Node 没配测试命令 → test=SKIPPED，不能算 SUCCESS")
    void nodeWithoutTestCommandIsSkipped(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("package.json"), "{}");
        FakeRunner runner = new FakeRunner();

        VerifyResult r = new NodeWorkflowEngine().verify(ctx(dir, dir, null, null), runner);

        assertEquals(VerifyResult.SUCCESS, r.build());
        // "没测" 和 "测了通过" 是两件事，混成一样会让报告失去参考价值
        assertEquals(VerifyResult.SKIPPED, r.test());
        assertEquals(List.of("npm run build"), runner.invoked);
    }

    @Test
    @DisplayName("Node 构建失败 → build=FAILED")
    void nodeBuildFailure(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("package.json"), "{}");
        FakeRunner runner = new FakeRunner();
        runner.preset.put("npm run build", new CommandRunner.Result(2, "TS2304: Cannot find name 'x'"));

        VerifyResult r = new NodeWorkflowEngine().verify(ctx(dir, dir, null, null), runner);

        assertEquals(VerifyResult.FAILED, r.build());
        assertTrue(r.detail().contains("TS2304"));
    }

    @Test
    @DisplayName("Node 引擎不接管有 pom.xml 的目录")
    void nodeSkipsWhenPomPresent(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        Files.writeString(dir.resolve("package.json"), "{}");

        assertFalse(new NodeWorkflowEngine().supports(ctx(dir, dir, null, null)));
    }

    // ---------- 兜底引擎 ----------

    @Test
    @DisplayName("兜底引擎给出 SKIPPED 并说明原因，不假装成功")
    void fallbackIsExplicitlySkipped(@TempDir Path dir) {
        VerifyResult r = new FallbackWorkflowEngine().verify(ctx(dir, dir, null, null), new FakeRunner());

        assertEquals(VerifyResult.SKIPPED, r.build());
        assertEquals(VerifyResult.SKIPPED, r.test());
        // 这条日志是给看报告的人用的：必须说清"没验"，否则界面会显示成功而一个字节都没编译过
        assertTrue(r.logs().stream().anyMatch(l -> l.message().contains("不代表已验证")));
    }

    @Test
    @DisplayName("兜底引擎的 supports 恒为真且优先级最低")
    void fallbackAlwaysSupportsAndSortsLast(@TempDir Path dir) {
        FallbackWorkflowEngine f = new FallbackWorkflowEngine();

        assertTrue(f.supports(null), "传 null 也必须支持，否则其他引擎全不认时就没有兜底");
        assertTrue(f.priority() > new MavenWorkflowEngine().priority());
        assertTrue(f.priority() > new NodeWorkflowEngine().priority());
    }

    @Test
    @DisplayName("上下文判空安全：null 目录不炸")
    void nullContextIsSafe() {
        assertFalse(new MavenWorkflowEngine().supports(null));
        assertFalse(new NodeWorkflowEngine().supports(null));
        // 但没有工作目录时仍然能给出结论，而不是抛异常
        assertNotNull(new FallbackWorkflowEngine().verify(
                new WorkflowContext("T", 1L, "OTHER", null, null, null, null), new FakeRunner()).build());
    }
}
