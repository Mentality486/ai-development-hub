package com.aihub.common;

import java.nio.file.Path;

/**
 * 运行目录解析：所有"AI Hub 自己的目录"都从这里取，不在各处硬编码。
 *
 * <p><b>为什么必须这么改</b>：早期代码把 {@code /home/wangchong/ai-hub} 直接写死在四个地方
 * （执行根目录、Agent 配置目录、identity 目录、任务工作区）。本机跑得好好的，
 * 但一推到 GitHub Actions 立刻全线失败 —— runner 的用户是 {@code /home/runner}，
 * 那个路径既不存在也建不出来。表现是"测试步骤失败"：
 * {@code AgentModelRelay.prepare()} 写配置目录抛 IOException、降级成原生模式，
 * 于是所有断言 {@code relayed()==true} 的用例统统挂掉。
 *
 * <p>这不是测试的问题，是<b>代码只能在一台机器上跑</b>的缺陷。修法是让根目录可解析：
 * <ol>
 *   <li>系统属性 {@code aihub.home} —— 测试用它指到临时目录；</li>
 *   <li>环境变量 {@code AI_HUB_HOME} —— 部署时用它换位置；</li>
 *   <li>兜底 {@code ${user.home}/ai-hub} —— 和 README 里写的默认布局一致。</li>
 * </ol>
 *
 * <p>子目录一并在这里定义，避免"根目录改了、某个子目录忘了跟"。
 */
public final class HubPaths {

    /** 覆盖根目录的系统属性名，优先级最高（测试用）。 */
    public static final String PROPERTY = "aihub.home";

    /** 覆盖根目录的环境变量名，部署用。 */
    public static final String ENV = "AI_HUB_HOME";

    private HubPaths() {
    }

    /** AI Hub 的数据根目录，不含结尾斜杠。 */
    public static Path home() {
        String v = System.getProperty(PROPERTY);
        if (v == null || v.isBlank()) {
            v = System.getenv(ENV);
        }
        if (v == null || v.isBlank()) {
            v = System.getProperty("user.home") + "/ai-hub";
        }
        return Path.of(v.trim()).toAbsolutePath().normalize();
    }

    /** 字符串形式的根目录，给需要拼提示语的地方用。 */
    public static String homePath() {
        return home().toString();
    }

    /** Agent 的执行根目录：所有 cwd 必须落在它下面。 */
    public static Path workRoot() {
        return home();
    }

    /** 每个 Agent 一份的中转配置目录。 */
    public static Path agentProfiles() {
        return home().resolve("runtime/agent-profiles");
    }

    /** AI 虚拟员工的人格/规则文件目录。 */
    public static Path identity() {
        return home().resolve("identity");
    }

    /** 任务工作区的默认位置。 */
    public static Path worktrees() {
        return home().resolve("worktrees");
    }

    /** 任务工作区默认路径的字符串形式。 */
    public static String tasksWorktreePath() {
        return worktrees().resolve("tasks").toString();
    }
}
