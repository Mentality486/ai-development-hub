package com.aihub.common;

/**
 * 审批单的「看 + 批」口子，给微信这类聊天入口用。
 *
 * <p><b>为什么不是直接复用 {@link ApprovalDesk}</b>：Desk 只有一个
 * {@code statusOf}，是给"等审批结果的人"（调度器）用的轮询接口 ——
 * 它只需要知道 PENDING 还是 APPROVED。而微信里人要看到的是
 * 「哪个任务、要做什么、影响面多大」才敢点头，还要能真的把决定写回去。
 * 两件事的服务对象不同，混成一个接口会让调度器也被迫依赖一堆展示字段。
 *
 * <p><b>为什么写操作也要走 hub-common 的窄接口</b>：审批单住在
 * {@code hub-approval}，而微信入口在 {@code hub-channel}。让 channel 直接依赖
 * approval 会把"审批结果怎么用"和"审批单存在哪"绑死；更麻烦的是
 * {@code hub-approval} 已经依赖 {@code hub-agent}，channel 再依赖它，
 * 将来 approval 想复用 channel 的通知能力就成了环。
 * 与 {@link ApprovalDesk}、{@link ApprovalCloser} 是同一套路数。
 *
 * <p><b>这个接口刻意不做权限判断</b>：谁能批是调用方的事（微信侧要判
 * 账号绑定与团队长标记，网页侧走 Spring Security 的 {@code approval:decide}）。
 * 接口只负责"把决定写下去"，把两套权限模型隔开 ——
 * 混在一起的话，改微信侧的白名单规则会不知不觉改掉网页侧的判定。
 */
public interface ApprovalVoter {

    /** 一张单的对外快照。只带"人做决定需要看到的东西"，不带完整命令。 */
    record Snapshot(String approvalNo,
                    String title,
                    String requestType,
                    String riskLevel,
                    String taskNo,
                    String status,
                    String requester,
                    String matchedRule) {
    }

    /**
     * 按单号查快照。
     *
     * @return 查不到（含单号打错、被清理）返回 {@code null}
     */
    Snapshot view(String approvalNo);

    /**
     * 待处理的单子，按发起时间倒序。
     *
     * <p>微信里必须先能"看见有哪些在等我"，否则让人凭记忆敲单号 ——
     * 而单号是 {@code APR-10021} 这种，没人会去记。
     *
     * @param limit 最多几条；{@code <= 0} 按 5 条算（微信一屏能看清的量）
     */
    java.util.List<Snapshot> pending(int limit);

    /**
     * 做出决定。
     *
     * @param approve true 批准，false 驳回
     * @return {@code null} 表示成功；否则是**给人看的中文失败原因**
     *         （"这张单已经过期了""刚被别人处理过"）。用返回值而不是异常：
     *         微信这边要把原因原样复述给用户，异常里那套错误码在这里没有意义。
     */
    String decide(String approvalNo, boolean approve, String operator, String note);

    /**
     * 没有实现时的兜底。
     *
     * <p>返回"审批功能不可用"而不是假装成功 —— 聊天入口里"看起来批了、
     * 其实没批"是最坏的结果：Agent 还在等，人以为已经放行。
     */
    ApprovalVoter NONE = new ApprovalVoter() {
        @Override
        public Snapshot view(String approvalNo) {
            return null;
        }

        @Override
        public java.util.List<Snapshot> pending(int limit) {
            return java.util.List.of();
        }

        @Override
        public String decide(String approvalNo, boolean approve, String operator, String note) {
            return "审批功能当前不可用（审批模块没有装载），请到 Web 管理后台的审批中心处理。";
        }
    };
}
