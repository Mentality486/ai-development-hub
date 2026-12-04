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

    private SettingKeys() {
    }
}
