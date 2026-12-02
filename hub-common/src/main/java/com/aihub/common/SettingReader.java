package com.aihub.common;

/**
 * 系统设置的只读视图。
 *
 * <p>为什么是一个独立接口而不是直接用 SettingService：{@code hub-task} 只依赖
 * {@code hub-common / hub-agent / hub-project}，而设置服务住在 {@code hub-system}。
 * 让 hub-task 依赖 hub-system 会成环（hub-system ← hub-web ← ... 已是单向）。
 * 和 {@link AuditSink}、{@link MemoryRecaller} 同一套路数。
 *
 * <p>每个方法都要求调用方给默认值。这不是偷懒 —— 迁移还没跑、表被清空、
 * 有人手工删了一行，调度都必须照常工作。宁可退回硬编码的老值，也不能因为
 * 读不到一个数字就让整个任务队列停摆。
 */
public interface SettingReader {

    /** 什么都不做的空实现：所有键都取默认值。 */
    SettingReader NONE = new SettingReader() {
        @Override
        public int intValue(String key, int fallback) {
            return fallback;
        }

        @Override
        public boolean boolValue(String key, boolean fallback) {
            return fallback;
        }
    };

    int intValue(String key, int fallback);

    boolean boolValue(String key, boolean fallback);
}
