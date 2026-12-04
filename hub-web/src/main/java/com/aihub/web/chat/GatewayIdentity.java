package com.aihub.web.chat;

import com.aihub.system.entity.SysUser;
import com.aihub.system.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 网关口令绑定的身份。
 *
 * <p><b>为什么需要这个东西</b>：{@code /v1/chat/completions} 走的是共享口令
 * （{@code HUB_GATEWAY_TOKEN}），没有登录态，{@code WhoAmI.userId()} 是 null。
 * 而它请求体里有一个 {@code user} 字段，早先直接拿它当记忆键用 ——
 * <b>实测可以冒充任意账号</b>：填 {@code "user":"admin"}，admin 的 13 条私有记忆
 * 全部进了提示词（命中数逐条 +1），而且自动记忆还会把调用方说的话写进 admin 的
 * {@code scope_key}。读得到、也写得进，事后在记忆列表里分不清哪条是自己说的。
 *
 * <p><b>现在的规则</b>：身份只能来自<b>部署时的配置</b>，不能来自请求。
 * <ul>
 *   <li>配了 {@code HUB_GATEWAY_USER}（登录名）且账号存在且启用 →
 *       这把令牌就代表这个人。它说的话进这个人的记忆，用的是这个人的 AI 总管。</li>
 *   <li>没配（或配了但账号已删/被停用）→ 这把令牌<b>没有个人记忆</b>，
 *       只能拿到 SYSTEM / PROJECT / AGENT 三层与一份共用知识。</li>
 * </ul>
 *
 * <p><b>为什么不干脆让 {@code user} 必须能在 sys_user 里查到</b>：那样任何一个
 * 拿到令牌的调用方填 {@code "user":"admin"} 照样能通过校验 —— 校验的是"这个名字
 * 存在"，不是"你有权用这个名字"。身份必须绑在凭据上，不能绑在请求体里。
 */
@Component
public class GatewayIdentity {

    private static final Logger log = LoggerFactory.getLogger(GatewayIdentity.class);

    /** 环境变量名：网关口令代表哪个登录名。 */
    public static final String ENV_USER = "HUB_GATEWAY_USER";

    private final SysUserMapper userMapper;

    /**
     * 解析结果缓存。
     *
     * <p>只缓存"配置里写的是什么"，不缓存查库结果 —— 账号被删掉之后，
     * 缓存会让它继续以那个人的身份说话，而这正是要避免的情形。
     * 反过来每次都查一次是很便宜的（主键/唯一索引），没必要提前优化。
     */
    private final String configured;

    /** 配置有问题时只 warn 一次，不要每条消息都刷一行日志。 */
    private volatile boolean warned;

    /**
     * 生产用构造器：绑定名从环境变量 {@code HUB_GATEWAY_USER} 取。
     *
     * <p>必须显式 {@code @Autowired} —— 这个类有两个构造器，Spring 不会
     * 自己挑一个，实测启动报 {@code NoSuchMethodException: GatewayIdentity.<init>()}
     * （它退回去找无参构造器了），整个应用起不来。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public GatewayIdentity(SysUserMapper userMapper) {
        this(userMapper, System.getenv(ENV_USER));
    }

    /**
     * 显式指定绑定名的构造器，供测试用。
     *
     * <p>生产环境走上面那个 —— 它从环境变量取。做成两个构造器而不是让
     * 测试去改环境变量：{@code System.getenv} 在同一个 JVM 里改不动，
     * 一个能注入绑定名的口子比 {@code ProcessBuilder} 起子进程跑测试省事得多。
     */
    GatewayIdentity(SysUserMapper userMapper, String configuredName) {
        this.userMapper = userMapper;
        this.configured = configuredName == null || configuredName.isBlank()
                ? null : configuredName.trim();
        if (this.configured != null) {
            log.info("网关口令已绑定到账号「{}」：/v1 的对话会写进这个人的记忆与上下文",
                    this.configured);
        }
    }

    /**
     * 当前网关代表哪个账号。
     *
     * @return 账号；没配置、或配置的账号不存在/已停用时返回 {@code null}
     */
    public SysUser boundUser() {
        if (configured == null) {
            return null;
        }
        SysUser u;
        try {
            u = userMapper.selectActiveByUsername(configured);
        } catch (RuntimeException e) {
            warnOnce("网关口令绑定的账号查询失败（" + configured + "）：" + e.getMessage()
                    + " → 本次按「未绑定」处理，不写个人记忆");
            return null;
        }
        if (u == null) {
            warnOnce("网关口令绑定的账号「" + configured + "」不存在或已停用 → "
                    + "本次按「未绑定」处理，不写个人记忆。请检查 deploy/.env 里的 "
                    + ENV_USER + "，或者把这个变量留空");
            return null;
        }
        return u;
    }

    /** 绑定的登录名（作为记忆键用）；未绑定返回 {@code null}。 */
    public String boundUserKey() {
        SysUser u = boundUser();
        return u == null ? null : u.getUsername();
    }

    /** 绑定的账号 id；未绑定返回 {@code null}。 */
    public Long boundUserId() {
        SysUser u = boundUser();
        return u == null ? null : u.getId();
    }

    private void warnOnce(String msg) {
        if (!warned) {
            warned = true;
            log.warn(msg);
        }
    }
}
