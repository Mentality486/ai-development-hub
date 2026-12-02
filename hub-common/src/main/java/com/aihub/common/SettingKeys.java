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

    private SettingKeys() {
    }
}
