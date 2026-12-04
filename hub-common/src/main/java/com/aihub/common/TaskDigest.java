package com.aihub.common;

/**
 * 任务清单口子：让"小明"知道自己手上正在跑什么、最近干成了什么。
 *
 * <p><b>为什么定义在 hub-common</b>：和 {@link ProjectDigest} 同一个理由。
 * 调用方是 {@code hub-system}（拼 system prompt 时要列出任务），
 * 实现方是 {@code hub-task}（数据在 {@code hub_task} 表里）。
 * 接口放任一侧都会造成循环依赖 —— hub-task 已经依赖 hub-common，
 * 若接口放 hub-task，hub-system 就得反过来依赖它，而 hub-system 是
 * 最底层的身份模块，不该知道任务表长什么样。
 *
 * <p><b>这张口子补的是一个真实事故</b>：用户在微信里问"TASK-10018 到底改了
 * 哪些文件"，小明答"我这边没有 TASK-10018 的记录"。它没有说谎 ——
 * system prompt 里从头到尾没有任务清单这一节，它确实不知道。
 * 一个刚派完活的研发总监，转头就不认识自己派的单子，这件事本身就说不过去。
 *
 * <p><b>为什么按 userId 裁剪</b>：任务里带着用户原始需求原文，
 * 可能是别人的项目细节。团队长看全量，普通成员只看自己的，
 * 口径必须与任务中心页面一致 —— 否则会出现"页面上看不到、提示词里却有"。
 */
public interface TaskDigest {

    /**
     * 拼好的任务清单文本，可直接追加到 system prompt。
     *
     * <p>没有任务时返回空串 —— 调用方据此决定不加这一节，
     * 而不是留一个空标题在提示词里。
     *
     * @param userId 系统用户 id；null 表示没有登录态（如 /v1 共享口令、
     *               未绑定账号的微信身份），此时按全量处理
     */
    String digest(Long userId);

    /** 空实现：没有 hub-task 模块时用它兜底，避免调用方处处判 null。 */
    TaskDigest NONE = userId -> "";
}
