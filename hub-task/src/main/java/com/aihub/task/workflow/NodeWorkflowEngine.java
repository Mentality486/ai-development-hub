package com.aihub.task.workflow;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Node 工程的验收：{@code npm run build}，有测试脚本才跑 {@code npm test}。
 *
 * <p>和 Maven 引擎分开而不是揉成一个，是因为判断依据和命令都不同：
 * 混在一起的引擎里要写"先看 pom 再看 package.json"，
 * 一旦某个仓库两者都有，读代码的人就看不出到底会用哪个。
 *
 * <p>这里不装依赖。{@code node_modules} 缺失时构建会失败，这是<b>如实报告</b>——
 * 自动 {@code npm install} 会在验收阶段改工作区、拉网络、可能改动 lock 文件，
 * 相当于验收动作本身污染了待验收的结果。
 */
@Component
public class NodeWorkflowEngine implements WorkflowEngine {

    private static final int BUILD_TIMEOUT_SECONDS = 600;
    private static final int TEST_TIMEOUT_SECONDS = 900;

    @Override
    public String name() {
        return "node";
    }

    @Override
    public String displayName() {
        return "Node 构建与测试";
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public boolean supports(WorkflowContext ctx) {
        if (ctx == null || ctx.workDir() == null) {
            return false;
        }
        // 有 pom.xml 时让 Maven 引擎先接：前后端同仓时（pms-web 有 package.json、
        // pms-server 有 pom.xml）优先编译后端，前端构建慢且容易因 node_modules 缺失失败。
        if (Files.exists(ctx.workDir().resolve("pom.xml"))) {
            return false;
        }
        return Files.exists(ctx.workDir().resolve("package.json"));
    }

    @Override
    public VerifyResult verify(WorkflowContext ctx, CommandRunner runner) {
        List<VerifyResult.LogLine> logs = new ArrayList<>();

        List<String> buildCmd = ctx.hasConfiguredBuild()
                ? ctx.configuredBuild()
                : List.of("npm", "run", "build");

        logs.add(VerifyResult.LogLine.info("BUILD", "验收目录：" + ctx.workDir()));
        logs.add(VerifyResult.LogLine.info("BUILD", "执行 " + String.join(" ", buildCmd)));
        CommandRunner.Result build = runner.run(ctx.workDir(), buildCmd, BUILD_TIMEOUT_SECONDS);
        if (!build.ok()) {
            logs.add(VerifyResult.LogLine.error("BUILD",
                    "构建失败(exit=" + build.exit() + ")：\n" + truncate(build.output(), 4000)));
            return VerifyResult.buildFailed(truncate(build.output(), 800), logs);
        }
        logs.add(VerifyResult.LogLine.info("BUILD", "构建通过"));

        if (ctx.hasConfiguredTest()) {
            logs.add(VerifyResult.LogLine.info("TEST", "执行 " + String.join(" ", ctx.configuredTest())));
            CommandRunner.Result test = runner.run(ctx.workDir(), ctx.configuredTest(), TEST_TIMEOUT_SECONDS);
            if (!test.ok()) {
                logs.add(VerifyResult.LogLine.error("TEST",
                        "测试失败(exit=" + test.exit() + ")：\n" + truncate(test.output(), 4000)));
                return new VerifyResult(VerifyResult.SUCCESS, VerifyResult.FAILED,
                        "构建通过，测试失败", truncate(test.output(), 800), logs);
            }
            logs.add(VerifyResult.LogLine.info("TEST", "测试通过"));
            return VerifyResult.ok("构建与测试均通过", logs);
        }

        // 没配测试命令就记 SKIPPED，不能算 SUCCESS——"没测" 和 "测了通过" 是两件事，
        // 混成一样会让报告失去参考价值。
        logs.add(VerifyResult.LogLine.warn("TEST", "项目没有配置测试命令，跳过测试（记 SKIPPED）"));
        return new VerifyResult(VerifyResult.SUCCESS, VerifyResult.SKIPPED,
                "构建通过，未配置测试命令", "", logs);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(已截断)";
    }
}
