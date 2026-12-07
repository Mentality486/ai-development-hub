package com.aihub.web.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 网关口令的校验与轮换。
 *
 * <p><b>修复前的三个问题</b>：
 * <ol>
 *   <li><b>fail-open</b>：{@code if (expected != null && !expected.isBlank())} ——
 *       没配口令就<b>完全不校验</b>，接口对整个监听网段敞开。而它的实际效果是
 *       "能指挥本地 Agent 干活、还能合并代码回主干"，这是最不该敞开的东西。</li>
 *   <li><b>用 {@code equals} 比较</b>：按字节短路，比较耗时会随"前几位猜对了"
 *       变化。虽然网络抖动让这种计时攻击在公网上很难做，但这是零成本的修补，
 *       没有理由不做。</li>
 *   <li><b>无法轮换</b>：只有一个值，换口令必须停服务改环境变量再起。
 *       于是实际结果就是永远不换 —— 一把口令从部署用到现在。</li>
 * </ol>
 *
 * <p><b>为什么"多把口令"就是轮换</b>：轮换的安全意义在于"旧凭据泄露后能作废"。
 * 如果换口令必须停机，那泄露后你只有两个选择：冒着中断服务的风险立刻换，
 * 或者装作没发生。支持同时接受两把，就能做到：发新的 → 改网关配置 → 删旧的，
 * 全程不停机，且旧口令在第二步之后确实不再有效。
 *
 * <p>配置：{@code HUB_GATEWAY_TOKEN} 支持逗号分隔多值，
 * 例如 {@code 新口令,旧口令}。任何时候只有第一把会被 {@link #primary()} 用于提示。
 */
public final class GatewayToken {

    private static final Logger log = LoggerFactory.getLogger(GatewayToken.class);

    /** 环境变量名。 */
    public static final String ENV_TOKEN = "HUB_GATEWAY_TOKEN";

    private final String[] tokens;

    /**
     * @param configured 逗号分隔的口令串；空或空白表示<b>没有</b>配置
     */
    GatewayToken(String configured) {
        if (configured == null || configured.isBlank()) {
            this.tokens = new String[0];
        } else {
            this.tokens = java.util.Arrays.stream(configured.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toArray(String[]::new);
            if (this.tokens.length > 1) {
                log.info("网关口令配置了 {} 把（轮换中）：第一把用于提示，全部都能通过校验",
                        this.tokens.length);
            }
            // 刻意不打印口令本身，也不打印长度 —— 长度能缩小暴力枚举的空间。
        }
    }

    public static GatewayToken fromEnv() {
        return new GatewayToken(System.getenv(ENV_TOKEN));
    }

    /** 是否配了口令。没配时调用方必须拒绝请求（见 {@link #verify}）。 */
    public boolean configured() {
        return tokens.length > 0;
    }

    /** 配置的口令条数，用于"轮换中有几把"这种展示。 */
    public int size() {
        return tokens.length;
    }

    /**
     * 校验一个口令。
     *
     * <p><b>没配置时返回 false，也就是拒绝</b>。这一点是刻意的：
     * 修复前没配置等于放行，于是"忘了配"和"故意不配"在行为上没有区别，
     * 而后者是一个能把本地 Agent 交给任何人的后门。
     * 代价是升级后必须配一次口令才能用网关 —— 值得。
     *
     * @param provided 调用方提供的口令，可为 null
     */
    public boolean verify(String provided) {
        if (tokens.length == 0) {
            return false;
        }
        if (provided == null || provided.isEmpty()) {
            return false;
        }
        byte[] given = provided.getBytes(StandardCharsets.UTF_8);
        boolean any = false;
        // 不在匹配成功时提前 return：提前退出会让"第几把匹配"反映在耗时上。
        for (String t : tokens) {
            any |= MessageDigest.isEqual(given, t.getBytes(StandardCharsets.UTF_8));
        }
        return any;
    }

    /** 第一把口令，用于在页面上给一个"当前是这把"的提示（只给前 4 位）。 */
    public String hint() {
        if (tokens.length == 0) {
            return "(未配置)";
        }
        String t = tokens[0];
        return t.length() <= 4 ? "****" : t.substring(0, 4) + "****";
    }

    /**
     * 从 {@code X-Hub-Token} 或 {@code Authorization: Bearer} 里取出口令。
     *
     * <p>两种都收：Bearer 是 WeClaw 这类网关天然会发的（它把配置里的 api_key
     * 放 Bearer 里），只认前者会逼用户改网关配置，白白多一个出错点。
     */
    static String extract(String hubToken, String authorization) {
        if (hubToken != null && !hubToken.isBlank()) {
            return hubToken.trim();
        }
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String v = authorization.substring(7).trim();
            return v.isEmpty() ? null : v;
        }
        return null;
    }
}
