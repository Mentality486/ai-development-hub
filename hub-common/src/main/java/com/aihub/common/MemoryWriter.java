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

    /** 实现方是否可用，让调用方能区分"没记住"与"记忆模块没装"。 */
    default boolean available() {
        return true;
    }

    /** 空实现：没有记忆模块时用它兜底，避免调用方处处判 null。 */
    MemoryWriter NONE = (userKey, content, source) -> "记忆模块未启用";
}
