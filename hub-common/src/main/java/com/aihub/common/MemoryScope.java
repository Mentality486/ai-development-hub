package com.aihub.common;

import java.util.List;

/**
 * 记忆的五层作用域。
 *
 * <p><b>为什么单独建这个类而不是继续用 {@code Memory.SCOPE_*}</b>：写记忆的地方
 * （{@code hub-task} 的任务收尾、{@code hub-system} 的对话沉淀）都只能依赖
 * {@code hub-common}，看不到 {@code hub-memory} 里那个实体类。以前正因为如此，
 * {@link MemoryWriter} 只有一个「写用户层」的方法，五层里只有用户层有自动写入方，
 * 项目层、Agent 层、任务层、系统层在库里一直是空的 —— 页面上四层永远 0 条，
 * 召回也只可能召回用户偏好。
 *
 * <p>常量放在这里之后，{@code Memory.SCOPE_*} 直接引用它，两边不会再漂。
 */
public final class MemoryScope {

    /** 用户层：这个人的偏好、口头禅、工作习惯。归属键 = 登录名。 */
    public static final String USER = "USER";

    /** 项目层：项目结构、业务规则、技术规范、踩过的坑。归属键 = 项目 id。 */
    public static final String PROJECT = "PROJECT";

    /** Agent 层：某个 Agent 在哪类活上靠谱、在哪类活上翻过车。归属键 = agent_key。 */
    public static final String AGENT = "AGENT";

    /**
     * 任务层：单个任务的复盘。
     *
     * <p>刻意<b>不参与</b>通用召回（见 {@code MemoryService#recall}）：任务太具体，
     * 每次对话都往里塞会让提示词被一堆「TASK-10115 改了 3 个文件」占满。
     * 它的用途是按任务号回查 —— 复盘某个任务时把当时记下的东西调出来。
     */
    public static final String TASK = "TASK";

    /** 系统层：全团队适用的规矩与这台机器的事实。归属键固定 {@link #GLOBAL_KEY}。 */
    public static final String SYSTEM = "SYSTEM";

    /** 系统层的唯一归属键。 */
    public static final String GLOBAL_KEY = "global";

    /** 全部合法层级，顺序即拼接提示词时的优先级（系统最通用）。 */
    public static final List<String> ALL = List.of(SYSTEM, USER, PROJECT, AGENT, TASK);

    private MemoryScope() {
    }

    /** 归一化：大小写不敏感、去空白。非法值返回 null（调用方自己决定怎么报错）。 */
    public static String normalize(String scope) {
        String s = scope == null ? "" : scope.trim().toUpperCase();
        return ALL.contains(s) ? s : null;
    }

    /**
     * 该层是否必须有归属键。
     *
     * <p>系统层恒为 {@link #GLOBAL_KEY}；用户层留空会把一条个人偏好注入给所有人
     * （{@code MemoryService#create} 专门拦了这一条）；项目层、Agent 层、任务层
     * 留空同样会让「只对这个项目成立」的经验变成所有人的常识。
     */
    public static boolean requiresKey(String scope) {
        return !SYSTEM.equals(normalize(scope));
    }

    /** 给人看的中文名，用于日志与失败提示。 */
    public static String label(String scope) {
        return switch (scope == null ? "" : scope) {
            case USER -> "用户";
            case PROJECT -> "项目";
            case AGENT -> "Agent";
            case TASK -> "任务";
            case SYSTEM -> "系统";
            default -> String.valueOf(scope);
        };
    }
}
