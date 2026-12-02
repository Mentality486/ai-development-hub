package com.aihub.project.service;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * WSL 原生路径校验。
 *
 * <p>需求里这条是硬约束：<b>项目必须使用 WSL Linux 路径</b>，例如
 * {@code /home/用户名/projects/mgiot-pms}；禁止 {@code Z:\项目目录}、
 * {@code \\wsl.localhost\Ubuntu-24.04\...}。Windows 映射路径只能用于人工访问，
 * 不得作为 Agent 的执行工作区。
 *
 * <p><b>为什么不能只靠"看起来像不像绝对路径"来判断</b>：{@code /mnt/c/...} 也是
 * 以斜杠开头的绝对路径，但它走的是 9p 文件系统，实测带来三个真问题：
 * <ul>
 *   <li>权限语义不对 —— 所有文件在 Linux 侧都显示 uid=1000，{@code chmod} 基本无效；</li>
 *   <li>性能差一个数量级，Maven/node_modules 这类大量小文件的操作会慢到不可用；</li>
 *   <li>{@code git worktree} 在这种挂载上行为不稳定，任务隔离的前提就没了。</li>
 * </ul>
 * 所以这里显式拒绝 {@code /mnt/} 前缀，而不是只拦 {@code Z:} 和 {@code \\}。
 *
 * <p>这个类是纯函数式的，方便直接单测边界。
 */
public final class WslPath {

    private WslPath() {
    }

    /** 允许的 Linux 根目录前缀。{@code /mnt} 下的都算 Windows 挂载，一律拒绝。 */
    private static final Pattern WINDOWS_DRIVE = Pattern.compile("^[A-Za-z]:[\\\\/].*");
    private static final Pattern UNC = Pattern.compile("^\\\\\\\\[^\\\\]+\\\\.*");

    /**
     * 校验并规范化路径。
     *
     * @return 规范化后的绝对路径字符串
     * @throws IllegalArgumentException 路径不合法，message 是给人看的
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("项目路径不能为空");
        }
        String p = raw.trim();

        if (WINDOWS_DRIVE.matcher(p).matches()) {
            throw new IllegalArgumentException(
                    "不接受 Windows 盘符路径：" + p
                            + "。项目工作区必须是 WSL Linux 路径，例如 /home/wangchong/projects/mgiot-pms");
        }
        if (UNC.matcher(p).matches() || p.startsWith("\\\\")) {
            throw new IllegalArgumentException(
                    "不接受 UNC 网络路径：" + p
                            + "。\\wsl.localhost\\... 只能用于人工浏览，不能作为 Agent 的执行工作区");
        }
        if (p.startsWith("/mnt/")) {
            throw new IllegalArgumentException(
                    "不接受 /mnt/ 下的路径：" + p
                            + "。那是 Windows 盘在 WSL 里的挂载点，走 9p 文件系统：权限语义不对、"
                            + "性能差，git worktree 行为也不稳定。请把项目放到 /home/ 下的 Linux 原生目录");
        }
        if (!p.startsWith("/")) {
            throw new IllegalArgumentException("必须是无路径的绝对路径（以 / 开头）：" + p);
        }

        Path path = Path.of(p);
        if (path.getNameCount() == 0) {
            throw new IllegalArgumentException("不能把文件系统根目录 / 注册为项目：" + p);
        }
        // normalize 会消掉 .. 和多余的斜杠，避免 /home/a/../../etc 这种绕过
        Path normalized = path.normalize();
        if (!normalized.isAbsolute() || normalized.getNameCount() == 0) {
            throw new IllegalArgumentException("非法路径：" + p);
        }
        return normalized.toString();
    }

    /**
     * 是否位于某个根目录之下（按路径分段比较，不是字符串前缀）。
     *
     * <p>用 {@link Path#startsWith(Path)} 而不是 {@code String.startsWith}：
     * 后者会把 {@code /home/a/worktrees-old} 误判成在 {@code /home/a/worktrees} 之下。
     */
    public static boolean within(String root, String target) {
        try {
            Path r = Path.of(root).toAbsolutePath().normalize();
            Path t = Path.of(target).toAbsolutePath().normalize();
            return t.startsWith(r);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 依 project_type 给出默认构建命令；项目自己配了就用项目自己的。 */
    public static String defaultBuildCommand(String projectType) {
        return switch (projectType == null ? "" : projectType) {
            case "JAVA_MAVEN" -> "mvn -DskipTests compile";
            case "JAVA_GRADLE" -> "./gradlew classes -x test";
            case "NODE" -> "npm run build";
            case "PYTHON" -> "python3 -m compileall -q .";
            case "HYBRID" -> "mvn -DskipTests compile";
            default -> "";
        };
    }

    /** 依 project_type 给出默认测试命令。 */
    public static String defaultTestCommand(String projectType) {
        return switch (projectType == null ? "" : projectType) {
            case "JAVA_MAVEN" -> "mvn test";
            case "JAVA_GRADLE" -> "./gradlew test";
            case "NODE" -> "npm test";
            case "PYTHON" -> "python3 -m pytest -q";
            case "HYBRID" -> "mvn test";
            default -> "";
        };
    }

    /** 支持的 project_type 取值，给前端下拉与校验共用。 */
    public static List<String> supportedTypes() {
        return List.of("JAVA_MAVEN", "JAVA_GRADLE", "NODE", "PYTHON", "HYBRID", "OTHER");
    }
}
