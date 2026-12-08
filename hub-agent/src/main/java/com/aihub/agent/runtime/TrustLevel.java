package com.aihub.agent.runtime;

import java.util.Locale;

/**
 * Agent 的信任级别：决定"哪些动作还需要人点一下"。
 *
 * <p><b>为什么需要这个</b>：审批当初是按"命中规则"一刀切建单的，实测 27 张单里
 * 26 张是 {@code find .../docker -type f}、{@code grep -nE '^  [a-z-]+:' docker-compose.yml}、
 * {@code docker ps --format} 这类一个字节都改不了的命令，真该拦的只有 1 张
 * {@code git merge --ff-only}。人被假阳性淹没之后，那一张真危险的也会被顺手点掉 ——
 * 这不是"审批更严"，是审批失效。
 *
 * <p>所以改成按两件事分级：动作的性质（{@link PermissionPolicy.Risk}）、
 * 以及是哪个 Agent 在跑。同一个 {@code rm -rf}，刚接入的陌生 Agent 与用了两个月、
 * 成功率九成的 Agent 不该同等待遇 —— 但也不能简单"信它就全放开"，
 * 出仓库的动作（push / deploy / 生产库）无论多可信都要人点头。
 *
 * <p><b>三档的分界</b>：
 * <ul>
 *   <li>{@link #STRICT} —— 破坏性动作与本地基建也要批。给刚接入、行为还没观测过的 Agent。</li>
 *   <li>{@link #STANDARD}（默认）—— 只读、工作区编辑、本地基建（起停容器、装依赖、
 *       构建、{@code git merge --ff-only}）全部直接放行；只有破坏性动作
 *       （递归删除、改本地历史）与出仓库的动作（push / deploy / 生产库）才进审批。</li>
 *   <li>{@link #TRUSTED} —— 只批出仓库的动作。破坏性动作也直接做（留审计）。</li>
 * </ul>
 *
 * <p><b>为什么默认档把本地基建放出去</b>（2026-12-08 调整）：实测一次"改个 bug"
 * 的执行会跑 {@code docker compose ps}、{@code pip install}、{@code mvn -DskipTests compile}、
 * {@code git merge --ff-only origin/v2.x} —— 这些全部落在 LOCAL_INFRA，
 * 于是一次小修复能连出十几张单。用户的判断是"简单的问题就不要生成审批单"。
 * 这类动作的共同点是<b>失败能重来</b>：容器再起一次、依赖再装一次、
 * 快进合并不产生新提交，代价是几分钟，不是数据丢失。
 * 真正需要人点头的是"删掉没提交的东西"与"推出去给别人看"，它们分别对应
 * DESTRUCTIVE 与 PUBLISH，默认档仍然拦。
 */
public enum TrustLevel {

    STRICT,
    STANDARD,
    TRUSTED;

    /** 库里的值可能为空或拼错：一律按 STANDARD 处理，绝不因为读不懂就当成 TRUSTED。 */
    public static TrustLevel of(String raw) {
        if (raw == null || raw.isBlank()) {
            return STANDARD;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return STANDARD;
        }
    }

    /**
     * 这个级别下，该类动作是否还需要人工审批。
     *
     * <p><b>只有 TRUSTED 能省掉中间地带</b>，STANDARD 与 STRICT 的差别只在
     * "工作区内的删除算不算事"：
     * <ul>
     *   <li>只读与工作区内编辑：三档都放行 —— 这类动作靠 {@code git diff} 就能审完，
     *       再要一次点击只是重复劳动，也正是"简单操作不要再审批"的落点。</li>
     *   <li>本地基建（起停容器、装依赖）与破坏性动作：STANDARD / STRICT 要批，
     *       TRUSTED 放行。{@code docker compose down} 停掉的可能是别人正在用的环境，
     *       它比"改一个文件"重，但比"推主分支"轻，正好落在信任级别要管的那一段。</li>
     *   <li>出仓库的动作：三档都要批。失败的代价不是"多花几分钟"，而是"别人的分支被覆盖"。</li>
     * </ul>
     */
    public boolean needsApproval(PermissionPolicy.Risk risk) {
        return switch (risk) {
            case NONE, WORKSPACE -> false;
            // 本地基建：起停容器、装依赖、跑构建、快进合并。只有 STRICT 才问。
            // 依据是实测：一次"改个小 bug"会连出十几张这种单，而它们失败的代价
            // 是"重来一遍几分钟"，不是数据丢失。见类注释。
            case LOCAL_INFRA -> this == STRICT;
            // 破坏性：递归删除、改本地历史。可能丢掉没提交的东西，默认要问。
            case DESTRUCTIVE -> this != TRUSTED;
            // 出仓库的动作不分信任级别：push / merge / deploy / 生产库 / 集群
            case PUBLISH -> true;
            case BOUNDARY -> true;
        };
    }

    public String label() {
        return switch (this) {
            case STRICT -> "严格";
            case STANDARD -> "标准";
            case TRUSTED -> "信任";
        };
    }
}
