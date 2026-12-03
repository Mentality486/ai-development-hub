package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.ChannelUser;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 渠道身份解析：把"一条进来的消息"翻译成"谁发的、归到哪个会话"。
 *
 * <p><b>这个类是 R1 缺陷的处理落点，必须读懂这段再改代码。</b>
 *
 * <p>核实结论（见 {@code docs/WeClaw协议核实报告.md}）：WeClaw 的 HTTP 模式
 * 请求体<b>只有 {@code model} 与 {@code messages}，不含任何发送者标识</b>。
 * 它本地的 {@code conversationID} 不会发给我们。所以在 HTTP 模式下，
 * 服务端<b>原则上无法区分是哪个微信用户发来的消息</b>。
 *
 * <p>由此产生两种身份来源，必须显式区分并如实记录：
 * <ul>
 *   <li>{@link ChannelSession#SOURCE_IDENTIFIED} —— 请求里真的带了用户标识
 *       （例如我们自己的测试、或将来给 WeClaw 打了补丁）。这是正常情况。</li>
 *   <li>{@link ChannelSession#SOURCE_INFERRED} —— 拿不到标识，按"默认用户"处理。
 *       这不是"猜"，而是一个明确的产品决策：单账号自用时它就是对的。</li>
 * </ul>
 *
 * <p><b>为什么不能假装拿到了身份</b>：如果把 INFERRED 当成 IDENTIFIED 悄悄处理，
 * 那么将来接第二个微信号时，两个人的对话会静默地混进同一个上下文，
 * 而页面上看起来一切正常。把它标记出来，问题才看得见。
 *
 * <p><b>白名单是硬门</b>：无论哪种来源，未获准的用户一律拒绝。
 * 需求安全第 1 条就是"不允许任意用户通过微信控制本地 Shell"。
 */
@Service
public class ChannelIdentityService {

    private static final Logger log = LoggerFactory.getLogger(ChannelIdentityService.class);

    private final HubChannelMapper channelMapper;
    private final ChannelUserMapper userMapper;
    private final ChannelSessionMapper sessionMapper;

    public ChannelIdentityService(HubChannelMapper channelMapper,
                                  ChannelUserMapper userMapper,
                                  ChannelSessionMapper sessionMapper) {
        this.channelMapper = channelMapper;
        this.userMapper = userMapper;
        this.sessionMapper = sessionMapper;
    }

    /**
     * 一次身份解析的结果。
     *
     * @param session  会话（不存在则创建）
     * @param channel  渠道
     * @param externalUserId 实际使用的用户标识
     * @param inferred 身份是否是推断出来的（true = 请求里没有标识）
     */
    public record Resolved(ChannelSession session, HubChannel channel,
                           String externalUserId, boolean inferred) {
    }

    /**
     * 解析（必要时创建）会话。
     *
     * @param channelKey     渠道标识，为空时用默认渠道
     * @param externalUserId 请求里带的用户标识，可能为空（HTTP 模式常态）
     * @throws BusinessException 白名单拒绝时抛出，message 是给用户看的中文
     *
     * <p>{@code noRollbackFor = BusinessException.class} 不能省。这里被
     * {@link WeChatInboundService#handle} 调用，而那个方法自己也带
     * {@code @Transactional}，于是两者共用同一个物理事务。白名单拒绝时本方法
     * 抛 {@code BusinessException}，外层 {@code catch} 住并决定"回用户一句话、
     * 不落库"，一切看起来正常 —— 但 Spring 在异常穿过本方法的代理边界时已经把
     * 事务标成 rollback-only 了，外层提交时必然抛
     * {@code UnexpectedRollbackException: Transaction rolled back because it has
     * been marked as rollback-only}。
     *
     * <p>实测后果比"日志难看"严重：被拒消息的日志里看到的是"事务回滚"而不是
     * "没权限"，排查方向直接被带到事务配置上。而拒绝是**业务结果**（这个用户
     * 本来就不该被受理），不是故障，不该回滚 —— 外层还要靠这个事务写别的东西。
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public Resolved resolve(String channelKey, String externalUserId) {
        HubChannel channel = findChannel(channelKey);
        if (channel == null) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                    "没有可用的通信渠道。请先在「微信连接」里配置渠道");
        }

        String provided = externalUserId == null ? "" : externalUserId.trim();
        boolean inferred = provided.isEmpty();

        // 拿不到标识时用默认白名单用户。
        //
        // 取"最近还在说话的那个"，不是"第一个"。白名单按 id 升序，第一个往往
        // 是最早调试留下的记录：实测事故里旧机器人时代的 wangchong@im.wechat
        // 一直排在首位，重新扫码换机器人后这个标识在新机器人下已不存在，
        // 于是任务执行成功但回推被微信拒（ret=-3 invalid arguments），
        // 用户只看到"没收到结果"。最近活跃的那个才是真正在用的人。
        String effectiveId;
        ChannelUser member;
        if (inferred) {
            member = userMapper.selectMostRecentAllowed(channel.getId());
            if (member == null) {
                // 白名单里有人但都还没说过话（没有会话）时，退回第一个允许的用户 ——
                // 这是首次配置完就发消息的场景，机器人必须能应答。
                member = userMapper.selectFirstAllowed(channel.getId());
            }
            if (member == null) {
                // 没有任何白名单成员时，如果渠道允许未知用户，用固定占位；
                // 否则拒绝。默认是拒绝（allow_unknown=0）。
                if (channel.allowUnknownSender()) {
                    effectiveId = "anonymous";
                } else {
                    throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                            "这个微信号还没有被授权使用。请管理员在「微信连接 → 白名单」里"
                                    + "把你的微信标识加进来（当前 WeClaw 的 HTTP 模式不传发送者标识，"
                                    + "所以需要先在网关侧确认你的标识）");
                }
            } else {
                effectiveId = member.getExternalUserId();
                log.debug("HTTP 模式未携带发送者标识，按默认白名单用户 {} 处理", effectiveId);
            }
        } else {
            effectiveId = provided;
            member = userMapper.selectByExternalId(channel.getId(), effectiveId);
            if (member == null) {
                if (!channel.allowUnknownSender()) {
                    throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                            "发送者 " + effectiveId + " 不在白名单里。请联系管理员在"
                                    + "「微信连接 → 白名单」中添加");
                }
                log.warn("渠道 {} 允许未知用户，放行 {}", channel.getChannelKey(), effectiveId);
            } else if (!member.allowedFlag()) {
                // 在白名单里但被停用 —— 与"不在白名单"是两种不同的拒绝原因，提示要区分
                throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                        "发送者 " + effectiveId + " 的白名单权限已被停用");
            }
        }

        ChannelSession session = getOrCreateSession(channel, effectiveId, member,
                inferred ? ChannelSession.SOURCE_INFERRED : ChannelSession.SOURCE_IDENTIFIED);
        return new Resolved(session, channel, effectiveId, inferred);
    }

    /**
     * 按渠道 ID 解析身份。自研 iLink 通道用这个 —— 它手里有真实的 from_user_id。
     *
     * <p>与 {@link #resolve(String, String)} 的差别：那条是 WeClaw 的 HTTP 模式，
     * 拿不到标识只能推断；这条标识是真的，所以会话会标成 IDENTIFIED。
     *
     * @param channelId      渠道 ID（不是 key，因为轮询器手里只有 ID）
     * @param externalUserId 发送者标识，必须非空
     *
     * <p>同 {@link #resolve(String, String)} 的 {@code noRollbackFor}：白名单拒绝
     * 是业务结果不是故障，不能让外层事务跟着一起回滚。
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public Resolved resolveById(Long channelId, String externalUserId) {
        HubChannel channel = channelMapper.selectById(channelId);
        if (channel == null) {
            throw new BusinessException(ErrorCode.CHANNEL_NOT_READY,
                    "渠道不存在（id=" + channelId + "），可能已被删除");
        }
        String extId = externalUserId == null ? "" : externalUserId.trim();
        if (extId.isEmpty()) {
            // 自研通道不应该走到这里；真走到了说明协议层解析出了问题，
            // 不能当成"拿不到标识"悄悄降级，那会把缺陷掩盖掉。
            throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                    "自研通道必须提供发送者标识，但收到的是空值");
        }

        ChannelUser member = userMapper.selectByExternalId(channel.getId(), extId);
        if (member == null) {
            if (!channel.allowUnknownSender()) {
                throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                        "这个微信用户还没有被授权使用（" + extId + "）。"
                                + "请联系管理员在「微信连接 → 白名单」里添加");
            }
            log.warn("渠道 {} 允许未知用户，放行 {}", channel.getChannelKey(), extId);
        } else if (!member.allowedFlag()) {
            throw new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED,
                    "这个微信用户的权限已被停用（" + extId + "）");
        }

        ChannelSession session = getOrCreateSession(channel, extId, member,
                ChannelSession.SOURCE_IDENTIFIED);
        return new Resolved(session, channel, extId, false);
    }

    /**
     * 只查渠道 ID，不校验白名单、不建会话、不抛业务异常。
     *
     * <p>给「记录被拒消息」用：那条路径上 {@link #resolve} 刚抛过异常，
     * 手里没有任何渠道对象，但记录需要 channel_id 这个外键。取不到返回 null。
     */
    public Long channelIdOf(String channelKey) {
        HubChannel c = findChannel(channelKey);
        return c == null ? null : c.getId();
    }

    private HubChannel findChannel(String channelKey) {
        if (channelKey != null && !channelKey.isBlank()) {
            return channelMapper.selectByKey(channelKey.trim());
        }
        return channelMapper.selectDefault();
    }

    /**
     * 取已有会话或新建。
     *
     * <p>用 {@code session_key} 做幂等键而不是"先查后插"：
     * 两条消息几乎同时到达时，先查后插会撞唯一键抛异常；
     * 这里撞了就说明别人已经建好了，重新查一次即可。
     */
    private ChannelSession getOrCreateSession(HubChannel channel, String externalUserId,
                                              ChannelUser member, String identitySource) {
        String key = sessionKey(channel.getChannelKey(), externalUserId);
        ChannelSession exist = sessionMapper.selectByKey(key);
        if (exist != null) {
            // 身份来源可能在两次消息之间变化（比如网关升级后开始传 ID），
            // 以最新一次为准，避免页面上一直显示旧结论
            if (!identitySource.equals(exist.getIdentitySource())) {
                exist.setIdentitySource(identitySource);
                sessionMapper.updateById(exist);
            }
            // 绑定关系也可能变：白名单建好时没绑系统账号，事后管理员才绑上。
            // 不跟着更新的话，这个人以后发的每条消息都还用着系统兜底身份的小明 ——
            // 表现是"绑了账号但 AI 还是原来那个"，而页面上看不出任何异常。
            Long bound = member == null ? null : member.getUserId();
            if (bound != null && !bound.equals(exist.getUserId())) {
                exist.setUserId(bound);
                sessionMapper.updateById(exist);
                log.info("会话 {} 的系统账号绑定已更新为 {}", key, bound);
            }
            return exist;
        }

        ChannelSession s = new ChannelSession();
        s.setChannelId(channel.getId());
        s.setSessionKey(key);
        s.setExternalUserId(externalUserId);
        s.setUserId(member == null ? null : member.getUserId());
        s.setStatus(ChannelSession.STATUS_ACTIVE);
        s.setTitle(member != null && member.getDisplayName() != null
                ? member.getDisplayName()
                : externalUserId);
        s.setMessageCount(0);
        s.setIdentitySource(identitySource);
        try {
            sessionMapper.insert(s);
            log.info("新建渠道会话：渠道={} 用户={} 身份来源={}",
                    channel.getChannelKey(), externalUserId, identitySource);
        } catch (RuntimeException e) {
            // 并发插入撞唯一键：说明另一个线程刚建好，取回来用
            ChannelSession again = sessionMapper.selectByKey(key);
            if (again == null) {
                throw e;
            }
            return again;
        }
        return s;
    }

    /**
     * 会话键。
     *
     * <p><b>为什么不能直接拼 {@code channelKey + ":" + externalUserId}</b>：
     * 那是歧义的 —— {@code ("wechat", "user:1")} 与 {@code ("wechat:user", "1")}
     * 都会得到 {@code "wechat:user:1"}，两个不同的人会共用一个会话。
     * 这个缺陷是被单测 {@code sessionKeyDoesNotCollide} 抓出来的（第一版就是这么写的）。
     *
     * <p>修法：先各自哈希再拼，且哈希之间用 {@code |} 分隔 —— 哈希值只含 hex 字符，
     * 不可能含 {@code |}，所以拼接不再有歧义。
     *
     * <p>为什么还要哈希而不是用长度前缀：外部用户 ID 可能很长（微信标识带域名后缀），
     * 而 session_key 列只有 64 字符。双重 SHA-1 正好 40+1+40 = 81 —— 还是超了，
     * 所以最终对整体再取一次 SHA-1，输出固定 40 字符。
     */
    static String sessionKey(String channelKey, String externalUserId) {
        String c = channelKey == null ? "" : channelKey;
        String u = externalUserId == null ? "" : externalUserId;
        // 分别哈希消歧，再整体哈希收敛长度
        String raw = sha1(c) + "|" + sha1(u);
        return sha1(raw);
    }

    private static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            // SHA-1 是 JDK 必备算法，走不到这里；真走到了也不能让消息丢
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 渠道与其白名单概况，给「微信连接」页展示。 */
    public Map<String, Object> overview(String channelKey) {
        HubChannel c = findChannel(channelKey);
        Map<String, Object> m = new LinkedHashMap<>();
        if (c == null) {
            m.put("configured", false);
            return m;
        }
        m.put("configured", true);
        m.put("channelKey", c.getChannelKey());
        m.put("displayName", c.getDisplayName());
        m.put("channelType", c.getChannelType());
        // 通道实现：NATIVE = 自研 iLink 直连；WECLAW = 外部网关。
        // 页面上要据此决定"网关连接"那张卡是否有意义 —— 自研模式下
        // gateway_url 根本不参与收发，显示"连不上 18011"会误导人。
        m.put("transport", c.getChannelTransport());
        m.put("gatewayUrl", c.getGatewayUrl());
        m.put("status", c.getStatus());
        m.put("lastError", c.getLastError());
        m.put("lastHeartbeatAt", c.getLastHeartbeatAt());
        m.put("allowUnknown", c.allowUnknownSender());

        var users = userMapper.selectByChannel(c.getId());
        m.put("whitelistCount", users.size());
        m.put("whitelist", users);
        m.put("sessions", sessionMapper.selectByChannel(c.getId()));
        return m;
    }
}
