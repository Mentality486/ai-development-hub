package com.aihub.task.workflow;

import java.nio.file.Path;
import java.util.List;

/**
 * 验收时需要的全部上下文。
 *
 * <p>做成不可变对象而不是直接传 {@code TaskDispatcher}：引擎是给别人写的扩展点，
 * 拿到整个调度器意味着它能看到并调用取消任务、改状态、发通知——
 * 一个验收策略不该有这些权力。给它什么，它就只该能用什么。
 *
 * @param taskNo         任务编号，用于日志
 * @param taskId         任务主键
 * @param taskType       任务类型（CODE_CHANGE / DOCUMENT ...）
 * @param repoRoot       任务工作区根目录（Git Worktree）
 * @param workDir        已定位的构建目录：有 pom.xml 时是它所在的目录，可能等于 {@code repoRoot}
 * @param configuredBuild 项目配置里配的构建命令，没配为 {@code null}
 * @param configuredTest  项目配置里配的测试命令，没配为 {@code null}
 */
public record WorkflowContext(
        String taskNo,
        Long taskId,
        String taskType,
        Path repoRoot,
        Path workDir,
        List<String> configuredBuild,
        List<String> configuredTest) {

    /**
     * 项目是否显式配了构建命令。
     *
     * <p>配了就优先用配的，这是硬规则——项目可能有特殊 Profile
     * （如 {@code -Pprod}）或需要先跑代码生成，猜出来的默认命令会直接失败。
     */
    public boolean hasConfiguredBuild() {
        return configuredBuild != null && !configuredBuild.isEmpty();
    }

    public boolean hasConfiguredTest() {
        return configuredTest != null && !configuredTest.isEmpty();
    }

    /** 构建目录下有没有指定文件。 */
    public boolean hasFile(String fileName) {
        return workDir != null && java.nio.file.Files.exists(workDir.resolve(fileName));
    }
}
