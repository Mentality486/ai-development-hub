package com.aihub.task.workflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Java / Maven 工程的验收：{@code mvn compile} 然后 {@code mvn test}。
 *
 * <p>命令选择的优先级（顺序不能调换）：
 * <ol>
 *   <li>项目配置里显式配的 {@code build_command} / {@code test_command}——
 *       项目可能有特殊 Profile 或需要先跑代码生成，猜出来的会直接失败；</li>
 *   <li>没有配置时按目录里有没有 {@code pom.xml} 决定用 {@code mvn -q -DskipTests compile}。</li>
 * </ol>
 *
 * <p>注意 {@code -DskipTests} 而不是 {@code -Dmaven.test.skip=true}：前者只跳过执行、
 * 仍然编译测试代码。用后者的话测试代码写错了也发现不了，而"测试代码编译不过"
 * 恰恰是最常见的低级错误之一。
 */
@Component
public class MavenWorkflowEngine implements WorkflowEngine {

    /** 编译给 10 分钟：首次构建要下依赖。 */
    private static final int BUILD_TIMEOUT_SECONDS = 600;

    /** 测试给 20 分钟：集成测试会起容器。 */
    private static final int TEST_TIMEOUT_SECONDS = 1200;

    @Override
    public String name() {
        return "maven";
    }

    @Override
    public String displayName() {
        return "Maven 构建与测试";
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public boolean supports(WorkflowContext ctx) {
        if (ctx == null) {
            return false;
        }
        // 配了构建命令就按 Maven 处理：命令本身可能是 mvn，也可能被包了一层脚本，
        // 但用户既然配了，就说明他知道这个项目怎么构建，不该再猜。
        if (ctx.hasConfiguredBuild()) {
            return true;
        }
        return hasPom(ctx.workDir()) || hasPom(ctx.repoRoot());
    }

    private static boolean hasPom(Path dir) {
        return dir != null && Files.exists(dir.resolve("pom.xml"));
    }

    @Override
    public VerifyResult verify(WorkflowContext ctx, CommandRunner runner) {
        List<VerifyResult.LogLine> logs = new ArrayList<>();

        Path dir = ctx.workDir() != null ? ctx.workDir() : ctx.repoRoot();
        List<String> buildCmd = ctx.hasConfiguredBuild()
                ? ctx.configuredBuild()
                : List.of("mvn", "-q", "-DskipTests", "compile");
        List<String> testCmd = ctx.hasConfiguredTest()
                ? ctx.configuredTest()
                : List.of("mvn", "-q", "test");

        logs.add(VerifyResult.LogLine.info("BUILD", "验收目录：" + dir));

        logs.add(VerifyResult.LogLine.info("BUILD", "执行 " + String.join(" ", buildCmd)));
        CommandRunner.Result build = runner.run(dir, buildCmd, BUILD_TIMEOUT_SECONDS);
        if (!build.ok()) {
            logs.add(VerifyResult.LogLine.error("BUILD",
                    "编译失败(exit=" + build.exit() + ")：\n" + truncate(build.output(), 4000)));
            return VerifyResult.buildFailed(truncate(build.output(), 800), logs);
        }
        logs.add(VerifyResult.LogLine.info("BUILD", "编译通过"));

        logs.add(VerifyResult.LogLine.info("TEST", "执行 " + String.join(" ", testCmd)));
        CommandRunner.Result test = runner.run(dir, testCmd, TEST_TIMEOUT_SECONDS);
        if (!test.ok()) {
            // 测试红 = 验收没过（判失败的活由调度器做，这里只如实报 test=FAILED）。
            //
            // 曾经这里写的是"测试失败不判任务失败，可能是既有失败或环境问题"，
            // 结果是任务带着红测试进 SUCCESS，日志原文「任务成功：编译通过，测试失败」。
            // 「可能是既有失败」这种判断机器做不了，而把它当成功则一定错 ——
            // 系统该做的是如实判失败并写明是哪个用例红，由人决定要不要重试。
            logs.add(VerifyResult.LogLine.error("TEST",
                    "测试失败(exit=" + test.exit() + ")：\n" + truncate(test.output(), 4000)));
            return new VerifyResult(VerifyResult.SUCCESS, VerifyResult.FAILED,
                    "编译通过，测试失败", truncate(test.output(), 800), logs);
        }
        logs.add(VerifyResult.LogLine.info("TEST", "测试通过"));
        return VerifyResult.ok("编译与测试均通过", logs);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(已截断)";
    }
}
