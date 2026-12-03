package com.aihub.common;

/**
 * 「这个人是不是团队长」的只读视图。
 *
 * <p><b>为什么单独抽一个接口</b>：团队长标记存在 {@code sys_user.team_lead}，
 * 读取它需要 {@code SysUserMapper}，而那张表属于 {@code hub-system}。
 * 但判断"能不能用某个项目"的地方在 {@code hub-project}（项目归属）
 * 和 {@code hub-task}（派活入口），这两个模块都不依赖 {@code hub-system}，
 * 反向依赖会成环。
 *
 * <p>和 {@link SettingReader}、{@link AuditSink}、{@link MemoryRecaller}
 * 是同一套路数：能力住在下层，数据住在上层，中间用窄接口接通。
 *
 * <p><b>语义必须是"查不到就不算团队长"</b>：这个判断只会被用来<b>放宽</b>可见范围，
 * 所以取不到数据时一律返回 false —— 宁可让人多找一次团队长，也不能因为
 * 一次数据库抖动就把全团队的项目敞开。
 */
public interface TeamLeadReader {

    /** 什么都读不到时的空实现：所有人都不是团队长。 */
    TeamLeadReader NONE = userId -> false;

    /**
     * @param userId 系统用户 id，允许为 null（未绑定账号的微信身份）
     * @return true 表示这个人能看到团队全部成员与全部项目
     */
    boolean isTeamLead(Long userId);
}
