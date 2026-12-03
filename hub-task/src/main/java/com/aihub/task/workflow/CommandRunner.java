package com.aihub.task.workflow;

import java.nio.file.Path;
import java.util.List;

/**
 * 执行一条命令并拿到退出码与合并输出。
 *
 * <p>抽成接口而不是让引擎自己 {@code new ProcessBuilder}：
 * 引擎要能被单测（写一个只返回预设结果的假 runner 就行），
 * 而且超时、输出截断、工作目录这些容易写错的细节只该在一处实现。
 */
@FunctionalInterface
public interface CommandRunner {

    Result run(Path dir, List<String> command, int timeoutSeconds);

    /** 命令结果。{@code exit} 为 -1 表示没能跑起来（超时或 IO 失败），此时 {@code output} 是原因。 */
    record Result(int exit, String output) {
        public boolean ok() {
            return exit == 0;
        }

        public Result withOutput(String newOutput) {
            return new Result(exit, newOutput);
        }
    }
}
