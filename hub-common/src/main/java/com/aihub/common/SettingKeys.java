package com.aihub.common;

/**
 * 系统设置的键名常量。
 *
 * <p>放在 hub-common 是因为写入方（hub-system 的设置页）和读取方（hub-task 的调度器）
 * 分属两个模块。键名写错一个字母，读到的就是 null 然后静默用默认值 —— 页面改了半天
 * 没生效还不知道为什么。集中一处至少能靠编译器发现改漏。
 */
public final class SettingKeys {

    public static final String W_CAPABILITY = "dispatch.weight.capability";
    public static final String W_SUCCESS = "dispatch.weight.success";
    public static final String W_LOAD = "dispatch.weight.load";
    public static final String W_PREFERENCE = "dispatch.weight.preference";
    public static final String W_COST = "dispatch.weight.cost";
    public static final String RETRY_MAX = "dispatch.retry.max";
    public static final String TIMEOUT_MINUTES = "dispatch.timeout.minutes";
    public static final String QUEUE_MAX = "dispatch.queue.max";

    /**
     * 重复建单的拦截窗口（分钟）。0 = 不检查。
     *
     * <p>用户原话：「描述+图片不是一个问题吗 他怎么分派两个工单」「开工单的太频繁了」。
     * 同一个需求在半小时内被建成两个任务，代价是两个 worktree、两轮编译、两条重复回报，
     * 以及用户对"它到底在干什么"的怀疑。
     */
    public static final String DUPLICATE_WINDOW_MINUTES = "dispatch.duplicate.window-minutes";

    public static final String AUDIT_RETENTION_DAYS = "system.audit.retention-days";
    public static final String APPROVAL_EXPIRE_MINUTES = "system.approval.expire-minutes";
    public static final String AGENT_RUN_TIMEOUT_MINUTES = "system.agent.run-timeout-minutes";
    public static final String MEMORY_PER_SCOPE = "memory.recall.per-scope";
    public static final String MEMORY_ITEM_CHARS = "memory.recall.item-chars";
    public static final String MEMORY_TOTAL_CHARS = "memory.recall.total-chars";

    /** 自动沉淀：对话结束后由模型自己挑出值得记的事。1 = 开，0 = 关。 */
    public static final String MEMORY_AUTO_ENABLED = "memory.auto.enabled";
    /**
     * 自动沉淀的最短触发长度（用户这一句的字数）。
     *
     * <p>太短的话是「好」「继续」「嗯」这类回应，提炼不出东西白花一次模型调用；
     * 太长则整篇贴进来的日志都会被送去提炼，同样白花。所以是个双向的门槛，
     * 默认 12 是实测下来「一句话交代一件事」的量级。
     */
    public static final String MEMORY_AUTO_MIN_CHARS = "memory.auto.min-chars";

    /**
     * 规则判不准时是否问一次模型。1 = 开，0 = 关（关掉就纯规则，不花这次调用）。
     */
    public static final String INTENT_LLM_ENABLED = "intent.llm.enabled";

    /**
     * 任务工作区保留多少小时再自动回收。
     *
     * <p>0 = 立刻回收（不建议，用户往往要马上去看现场）；负数按默认值处理。
     */
    public static final String WORKTREE_RETENTION_HOURS = "system.worktree.retention-hours";

    /**
     * 执行日志（{@code agent_run_log}）保留多少天。
     *
     * <p>这张表是 Agent 每一条输出记录，三张日志表里增长最快的一个：
     * 实测四天 3527 行。它是排查「那一次到底发生了什么」的唯一依据，
     * 太短会让复盘无从下手；但它也最不值钱 —— 结论已经落在
     * {@code hub_task} 和交付物表里，这里留的是过程。
     */
    public static final String RUN_LOG_RETENTION_DAYS = "system.run-log.retention-days";

    /**
     * 任务日志（{@code hub_task_log}）保留多少天。
     *
     * <p>比执行日志重要一层：它是给用户看的推进过程（派了谁、卡在哪一步、
     * 为什么失败），任务详情页直接读它。所以默认留得比执行日志久。
     */
    public static final String TASK_LOG_RETENTION_DAYS = "system.task-log.retention-days";

    /**
     * 对话消息（{@code hub_conversation_message}）保留多少天。
     *
     * <p><b>只清已经结束的对话</b>：进行中的对话无论多久以前开的都不删，
     * 否则用户翻聊天记录时会突然少一段 —— 那比占几 MB 磁盘糟得多。
     */
    public static final String CONVERSATION_RETENTION_DAYS = "system.conversation.retention-days";

    private SettingKeys() {
    }
}
