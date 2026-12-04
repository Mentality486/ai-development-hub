package com.aihub.common;

/**
 * 记忆写入口子。
 *
 * <p><b>为什么需要它</b>：用户说「记住：我在做订单模块重构，版本号 v3.2」，
 * 这句话被判成闲聊（不再误派活）之后，如果只是回一句「好的记住了」而什么都没存，
 * 那比误派活更糟 —— 用户会以为系统记住了，下次问的时候却发现它不知道。
 * 承诺了就得真存。
 *
 * <p>和 {@link MemoryRecaller} 一样定义在 hub-common：调用方是 hub-system / hub-channel
 * （判意图的地方），实现方是 hub-memory。接口放任一方都会成环。
 *
 * <p><b>为什么返回 String 而不是抛异常</b>：写入失败的原因要能原样说给用户听
 * （最常见的是撞上了 {@code MemoryGuard} 的敏感信息拦截）。抛异常到了上层
 * 只剩一句「记住失败」，用户不知道该改什么；返回原因则可以直接回给用户。
 *
 * @see MemoryRecaller
 */
public interface MemoryWriter {

    /**
     * 写一条用户层记忆。
     *
     * @param userKey 用户标识，必须与 {@link MemoryRecaller#recall} 用的同一个值 ——
     *                写的时候用一种 key、读的时候用另一种，是"记了却取不到"的经典原因
     * @param content 记忆正文，调用方负责去掉「记住：」这类指令词
     * @param source  来源标记，见 {@code Memory.SOURCE_*}
     * @return null 表示成功；非 null 是给用户看的失败原因
     */
    String remember(String userKey, String content, String source);

    /**
     * 自动沉淀一条（对话结束后由模型提炼出来的）。
     *
     * <p>与 {@link #remember} 的差别不在写法，在<b>失败的处理方式</b>：
     * 用户明确说「记住这个」时，写失败必须告诉他（{@code remember} 返回原因）；
     * 而自动沉淀是他没要求过的动作，写失败还弹一句「没存成」只会让人困惑
     * ——「我什么时候让你记了？」。所以这个方法不返回人话，只回是否成功，
     * 失败的原因进日志。
     *
     * <p>默认实现退回 {@link #remember}：第三方实现（比如测试桩）只关心
     * 一条写入通道时不必两处都实现。
     */
    default boolean rememberAuto(String userKey, String content) {
        return remember(userKey, content, "AUTO") == null;
    }

    /**
     * 往<b>指定层</b>写一条记忆。
     *
     * <p><b>为什么需要它</b>：需求里的记忆分五层（用户/项目/Agent/任务/系统），
     * 但很长一段时间这张表只有 {@code scope = USER} 一个值 —— 库里其余四层恒定 0 条。
     * 原因不是读取路径缺了（{@code MemoryService#recall} 五层都在读），而是
     * <b>写入方只有「写用户层」这一个方法</b>：谁想记点项目层的经验、任务层的复盘，
     * 都没有地方可写。于是"五层记忆"实际退化成"用户偏好"一层。
     *
     * <p>层级语义见 {@link MemoryScope}。归属键的约束也由它定义：
     * 系统层恒为 {@code global}，其余四层必须给出归属键（留空会把一条
     * 只对某个项目/某个人成立的经验，变成对所有人和所有项目都生效的"常识"）。
     *
     * <p>默认实现<b>只支持用户层</b>，其余层返回一句明确的拒绝原因 ——
     * 这样第三方实现（测试桩）与 {@link #NONE} 不必为五层都写一遍；
     * 真实现若也走这个默认值，就会被"该层没有写入方"这句话直接暴露出来，
     * 而不是静默写进用户层造成归属错乱。
     *
     * @param scope    层级，取值见 {@link MemoryScope}
     * @param scopeKey 归属键（系统层传 {@link MemoryScope#GLOBAL_KEY} 或不传）
     * @param content  记忆正文，调用方负责去掉「记住：」这类指令词
     * @param source   来源标记，见 {@code Memory.SOURCE_*} 与 {@code AUTO}
     * @return null 表示成功；非 null 是给人看的失败原因
     */
    default String rememberIn(String scope, String scopeKey, String content, String source) {
        String s = MemoryScope.normalize(scope);
        if (s == null || MemoryScope.USER.equals(s)) {
            return remember(scopeKey, content, source);
        }
        return "记忆实现不支持写「" + MemoryScope.label(s) + "」层。";
    }

    /**
     * 往指定层自动沉淀一条（失败只记日志，不打扰用户）。
     *
     * <p>与 {@link #rememberAuto} 的关系同 {@link #rememberIn} 与 {@link #remember}：
     * 一个是"用户要求的"、一个是"系统自己总结的"，失败处理方式不同。
     */
    default boolean rememberAutoIn(String scope, String scopeKey, String content) {
        return rememberIn(scope, scopeKey, content, "AUTO") == null;
    }

    /**
     * 往指定层写一条<b>固定标题</b>的记忆：同一层、同一归属键、同一标题只保留一条。
     *
     * <p><b>为什么需要"固定标题"这种写法</b>：系统自己产出的记忆（任务复盘、Agent 战绩、
     * 项目最近交付、中枢运行概况）如果每次都追加一条，跑几百个任务之后就会把召回窗口占满 ——
     * 每层只取 {@code memory.recall.per-scope} 条（默认 8），用户自己的偏好会被系统流水
     * 挤出去，列表页也会变成一屏又一屏「任务复盘」。
     *
     * <p>语义是"这条摘要现在是什么"，不是"历史上发生过什么"。历史本来就在
     * {@code hub_task} / {@code hub_task_log} 里，记忆要存的是<b>下次能直接用的那句结论</b>。
     *
     * <p>默认实现退回 {@link #rememberIn}（只会追加，不会覆盖）：对测试桩够用；
     * 真实现若不覆写，症状是记忆条数缓慢增长而不是数据错乱，可以接受。
     *
     * @param title  固定标题，也是"覆盖哪一条"的键
     * @param source 来源标记；传 null 时按自动沉淀处理
     * @return null 表示成功；非 null 是给人看的失败原因
     */
    default String rememberTitled(String scope, String scopeKey, String title, String content,
                                  String source) {
        String body = title == null || title.isBlank() ? content : title + "：" + content;
        return rememberIn(scope, scopeKey, body, source);
    }

    /** 实现方是否可用，让调用方能区分"没记住"与"记忆模块没装"。 */
    default boolean available() {
        return true;
    }

    /** 空实现：没有记忆模块时用它兜底，避免调用方处处判 null。 */
    MemoryWriter NONE = (userKey, content, source) -> "记忆模块未启用";
}
