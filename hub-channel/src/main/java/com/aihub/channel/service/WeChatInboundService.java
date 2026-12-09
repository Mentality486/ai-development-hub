package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.entity.HubMessage;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubMessageMapper;
import com.aihub.channel.wechat.ILinkClient;
import com.aihub.channel.wechat.ILinkTypes;
import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.llm.CommandService;
import com.aihub.system.llm.LlmClient;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 微信消息的完整处理链：入站落库 → 交给总指挥 → 出站落库 → 推送回微信。
 *
 * <p>这条链的顺序是刻意的，不能调换：
 * <ol>
 *   <li><b>先做去重</b> — 同一 externalMsgId 已处理过就直接返回，
 *       否则重复推送会让同一个需求被执行两次。</li>
 *   <li><b>入站消息先落库</b> — 万一后续处理崩了，至少能查到"用户说过什么"。</li>
 *   <li><b>再交给总指挥</b> — 走 {@link CommandService}，与 Web 端对话是同一条链路。</li>
 *   <li><b>出站消息落库后推送</b> — 先记后发，避免进程崩在两者之间时丢记录。</li>
 * </ol>
 *
 * <p><b>为什么失败也要回复用户</b>：需求模块四明确要求"不支持的任务必须明确告诉用户原因，
 * 不得假装执行成功"。所以这里捕获所有异常并转成一句人话回给用户。
 *
 * <p>本类有两个入口：
 * <ul>
 *   <li>{@link #handle} — 兼容 WeClaw 的 HTTP 模式（拿不到发送者标识，标记 INFERRED）</li>
 *   <li>{@link #handleWithNative} — 自研 iLink 通道（有 from_user_id，标记 IDENTIFIED，
 *       且能主动回推）</li>
 * </ul>
 */
@Service
public class WeChatInboundService {

    private static final Logger log = LoggerFactory.getLogger(WeChatInboundService.class);

    private final ChannelIdentityService identityService;
    private final ChannelSendService sendService;
    private final CommandService commandService;
    private final HubMessageMapper messageMapper;
    private final ChannelSessionMapper sessionMapper;
    private final ChannelTaskRouter taskRouter;
    private final com.aihub.channel.mapper.ChannelUserMapper channelUserMapper;
    /**
     * 记"被白名单拒掉的消息"。用 ObjectProvider 注入是因为这个类在不少单测里
     * 被手工 new —— 直接放进构造器会让那些测试全要改，而审计/记录这类旁路
     * 不该变成构造器的必填项。
     */
    private final org.springframework.beans.factory.ObjectProvider<ChannelRejectRecorder> rejectRecorder;
    /**
     * 用来把"绑定的系统账号 id"翻译成"登录名"，好让记忆的 key 与网页端一致。
     *
     * <p>允许为 null（单测手工 new 时不传）：拿不到就退回微信标识，
     * 记忆少命中一条而已，不该让整条消息处理失败。
     */
    private final com.aihub.system.mapper.SysUserMapper userMapper;
    /**
     * 对话表。派活/查询的往返也要进模型上下文 —— 见 {@link #recordRoutedExchange}。
     *
     * <p>允许为 null（单测手工 new 时不传）：少写两条对话而已，
     * 不该让派活本身失败。
     */
    private final com.aihub.system.conversation.ConversationService conversation;

    public WeChatInboundService(ChannelIdentityService identityService,
                                ChannelSendService sendService,
                                CommandService commandService,
                                HubMessageMapper messageMapper,
                                ChannelSessionMapper sessionMapper,
                                ChannelTaskRouter taskRouter,
                                com.aihub.channel.mapper.ChannelUserMapper channelUserMapper) {
        this(identityService, sendService, commandService, messageMapper, sessionMapper,
                taskRouter, channelUserMapper, null, null, null);
    }

    public WeChatInboundService(ChannelIdentityService identityService,
                                ChannelSendService sendService,
                                CommandService commandService,
                                HubMessageMapper messageMapper,
                                ChannelSessionMapper sessionMapper,
                                ChannelTaskRouter taskRouter,
                                com.aihub.channel.mapper.ChannelUserMapper channelUserMapper,
                                org.springframework.beans.factory.ObjectProvider<ChannelRejectRecorder> rejectRecorder) {
        this(identityService, sendService, commandService, messageMapper, sessionMapper,
                taskRouter, channelUserMapper, rejectRecorder, null, null);
    }

    public WeChatInboundService(ChannelIdentityService identityService,
                                ChannelSendService sendService,
                                CommandService commandService,
                                HubMessageMapper messageMapper,
                                ChannelSessionMapper sessionMapper,
                                ChannelTaskRouter taskRouter,
                                com.aihub.channel.mapper.ChannelUserMapper channelUserMapper,
                                org.springframework.beans.factory.ObjectProvider<ChannelRejectRecorder> rejectRecorder,
                                com.aihub.system.mapper.SysUserMapper userMapper) {
        this(identityService, sendService, commandService, messageMapper, sessionMapper,
                taskRouter, channelUserMapper, rejectRecorder, userMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WeChatInboundService(ChannelIdentityService identityService,
                                ChannelSendService sendService,
                                CommandService commandService,
                                HubMessageMapper messageMapper,
                                ChannelSessionMapper sessionMapper,
                                ChannelTaskRouter taskRouter,
                                com.aihub.channel.mapper.ChannelUserMapper channelUserMapper,
                                org.springframework.beans.factory.ObjectProvider<ChannelRejectRecorder> rejectRecorder,
                                com.aihub.system.mapper.SysUserMapper userMapper,
                                com.aihub.system.conversation.ConversationService conversation) {
        this.identityService = identityService;
        this.sendService = sendService;
        this.commandService = commandService;
        this.messageMapper = messageMapper;
        this.sessionMapper = sessionMapper;
        this.taskRouter = taskRouter;
        this.channelUserMapper = channelUserMapper;
        this.rejectRecorder = rejectRecorder;
        this.userMapper = userMapper;
        this.conversation = conversation;
    }

    /**
     * 只在拒绝路径上用来定位渠道 ID。
     *
     * <p>故意不复用上面的 {@code resolve} 结果 —— 它刚抛过异常，手里没有渠道对象。
     * 这里走 {@link ChannelIdentityService#channelIdOf}：只读、不校验白名单、
     * 不抛业务异常。取不到就返回 null 让调用方跳过记录，绝不让"记不下来"
     * 把拒绝流程再挂一次。
     */
    private Long resolveChannelId(String channelKey) {
        try {
            return identityService.channelIdOf(channelKey);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ChannelRejectRecorder rejectRecorder() {
        return rejectRecorder == null ? null : rejectRecorder.getIfAvailable();
    }

    /**
     * 这条消息该走哪个系统账号的 AI 总管。
     *
     * <p>先看会话上记的 {@code user_id}（建会话时从白名单拍下来的快照），
     * 为空再回查白名单 —— 会话是历史快照，用户可能是在会话建好之后才被
     * 绑上账号的，只看快照就会一直用兜底的小明。
     *
     * <p>返回 {@code null} 表示这个微信没绑任何账号，调用方会退回系统兜底身份。
     */
    private Long identityUserId(ChannelSession session) {
        if (session == null) {
            return null;
        }
        if (session.getUserId() != null) {
            return session.getUserId();
        }
        if (channelUserMapper == null || session.getChannelId() == null) {
            return null;
        }
        try {
            var member = channelUserMapper.selectByExternalId(
                    session.getChannelId(), session.getExternalUserId());
            return member == null ? null : member.getUserId();
        } catch (RuntimeException e) {
            log.debug("回查白名单失败（按未绑定处理）：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 判定该干什么，并给出这句话的回复。
     *
     * <p><b>这是原来最要命的缺口</b>：以前这里只有 {@code commandService.chatOnce}
     * 一条路，于是"帮我改个 bug"和"你好"得到同一种对待 —— 都只是回一段话，
     * 任务中心永远是空的。
     *
     * <p>现在先问 {@link ChannelTaskRouter}：要干活就建任务并把回执交回来，
     * 要查状态就用真实数据答，两者都不沾才交给总指挥聊天。
     * 聊天分支返回 {@code null}，由调用方去走 {@code chatOnce} ——
     * 路由本身不持有对话历史，也不该替对话决定怎么说。
     */
    private String routeOrChat(ChannelSession session, String text) {
        return routeOrChat(session, text, List.of(), null);
    }

    /**
     * 同上，但可能带图。
     *
     * <p><b>带图时不派任务，一律走对话</b>。理由：Agent 那边（claude-code /
     * codex / opencode）的 ACP 通道只接受文本 prompt，没有传图的能力；
     * 硬把图文消息派成任务，结果是 Agent 拿到一句"用户发了张图"然后什么也做不了，
     * 还要白占一个 worktree、跑一次编译。带图就让小明先看懂图、和用户说清楚，
     * 用户需要动手时再单独交代一句（那时是纯文本，派任务没问题）。
     */
    private String routeOrChat(ChannelSession session, String text, List<String> imageDataUrls) {
        return routeOrChat(session, text, imageDataUrls, null);
    }

    /**
     * 同上，另外可以带一份"网关手里的历史"。
     *
     * <p>只有 WeClaw 的 HTTP 模式会带：它在请求体 {@code messages} 里塞了自己维护的
     * 一段对话。中枢有历史就用中枢的，中枢没有（刚点过「重新开始」、换了会话、
     * 或者这段对话比这条链路还早）才采用它 —— 否则用户前面说的话会被静默删掉。
     * 二选一的判断在 {@code CommandService.pickHistory}，这里只负责传。
     *
     * <p><b>只在聊天分支用</b>：派任务的回执、查状态的答复都是中枢自己算出来的，
     * 和"用户之前聊过什么"无关；把它们也接上历史只会让模型多背一段无关的话。
     */
    private String routeOrChat(ChannelSession session, String text, List<String> imageDataUrls,
                              List<LlmClient.Msg> gatewayHistory) {
        boolean hasImages = imageDataUrls != null && !imageDataUrls.isEmpty();
        if (!hasImages) {
            ChannelTaskRouter.Routed r = taskRouter.route(session, text);
            if (r.kind() != ChannelTaskRouter.Kind.CHAT) {
                recordRoutedExchange(session, text, r.reply(), r.projectId());
                return r.reply();
            }
            // 聊天也要带上项目上下文：用户刚问过"mgiot-pms 是干什么的"，
            // 下一句"那它的登录模块呢"，不带 projectId 小明就接不上，
            // 只能再去问一遍是哪个项目 —— 而这本来就是它该记住的事。
            //
            // 显式传 userId：微信这条链路没有 HTTP 请求上下文，
            // SecurityContextHolder 是空的，不传就永远落到系统兜底身份上，
            // 于是所有用户共用一个小明 —— 白名单里绑了系统账号也白绑。
            // 走 identityUserId 而不是直接读 session.getUserId()：
            // 会话是建会话那一刻的快照，管理员事后才把这条微信绑上账号时，
            // 快照里还是 null，得回查白名单才认得出来。
            return commandService.chatOnceFor(identityUserId(session), session.getSessionKey(),
                    channelUserKey(session), r.projectId(), null, text, gatewayHistory);
        }
        // 带图不派任务，但项目照样认：用户发了张报错截图又说"pms 里这个怎么修"，
        // 认出项目后记下来，下一条纯文字就能直接派活，不用再重复项目名。
        Long mentioned = taskRouter.mentionProject(session, text);
        return commandService.chatOnceWithImagesFor(identityUserId(session), session.getSessionKey(),
                channelUserKey(session),
                mentioned != null ? mentioned : session.getProjectId(),
                null, text, imageDataUrls);
    }

    /**
     * 把派活/查询的往返写进对话表。
     *
     * <p><b>这里曾经漏掉一半对话，是真实事故</b>：派活与命令走的都是路由分支，
     * 路由分支只回 {@code reply}，什么都不落 —— 于是模型的上下文里只有后来的
     * 「任务完成」推送（那是 TaskOutcomeNotifier 写的），看不到用户当时的请求，
     * 也看不到自己说过的「收到，已拆成 2 步」。实测模型会当场承认
     * 「我的历史里只有任务推送」，然后把它从没说过的"后续任务"编出来 ——
     * 一半真一半假的上下文比全没有更危险。
     *
     * <p>统一记所有非 CHAT 档（TASK/QUERY/命令），不做选择性持久化：
     * 用户说的话永远值得进上下文，而"哪类值得记"的判断一旦写死在代码里，
     * 就会再造 M1 式的隐形不对称 —— 缺口的形状是看不见的。/help 这类样板
     * 会占一点历史窗口，但窗口只留最近 20 条，自然稀释。
     *
     * <p>聊天分支不经过这里：{@code chatOnceFor} 内部已经先存用户话、答完存回复。
     *
     * <p><b>为什么整体 try/catch</b>：调用点在事务里。对话写失败不该连累
     * 刚建好的任务 —— rollback 会把任务一起吞掉，用户那边却已经在等结果了。
     * {@code appendUserTracked} 内部虽然吞掉了写消息的异常，
     * 但 {@code openActive} 还在它的 try 外面，这里再兜一层才算兜住。
     *
     * @param projectId 路由认出来的项目（{@code Routed.projectId()}），
     *                  没有就退回会话上锚定的；都为 null 就不绑
     */
    private void recordRoutedExchange(ChannelSession session, String text, String reply, Long projectId) {
        if (conversation == null || session == null) {
            return;
        }
        try {
            com.aihub.system.conversation.ConversationService.Appended appended =
                    conversation.appendUserTracked(session.getSessionKey(), identityUserId(session),
                            com.aihub.system.conversation.HubConversation.CHANNEL_WECHAT,
                            projectId != null ? projectId : session.getProjectId(), text, 0);
            conversation.appendAssistant(appended.conversation(), reply, 0, 0);
        } catch (RuntimeException e) {
            log.warn("派活/查询的往返没能写进对话（sessionKey={}）：{}",
                    session.getSessionKey(), e.getMessage());
        }
    }

    /**
     * 记忆要用的用户标识。
     *
     * <p><b>这里曾经缀了 "wx:" 前缀，是个真实事故</b>：本意是"让人看出这条记忆来自微信"。
     * 但记忆页给用户的填写提示是「填微信里看到的那串，如 wangchong@im.wechat」，
     * 用户照着填了裸值，代码却拿 {@code "wx:" + externalUserId} 去查 ——
     * 前缀一加就永远查不到。库里有「王冲喜欢直接给结论，不要铺垫」这条记忆，
     * 小明在微信里却一直答"不记得我"，而 {@code hit_count} 停在 1 从没涨过。
     * 这类故障没有任何报错：记忆没命中只是"少了段上下文"，看起来就像模型记性差。
     *
     * <p><b>现在优先用绑定的系统账号的登录名</b>。原因：网页端记的 key 是
     * {@code WhoAmI.username()}，微信端如果继续用 {@code xxx@im.wechat}，
     * 同一个人的两个入口就各记各的 —— 实测库里同时存在
     * {@code scope_key='admin'} 与 {@code scope_key='o9cq80…@im.wechat'} 两条，
     * 网页上说过的偏好在微信里一律不认。同一个人只该有一份记忆。
     *
     * <p>没绑账号时退回裸 externalUserId（不缀前缀）：那时确实不知道他是谁，
     * 但至少保证同一条微信的多次会话用的是同一个 key。
     */
    private String channelUserKey(ChannelSession session) {
        if (session == null || session.getExternalUserId() == null) {
            return null;
        }
        Long userId = identityUserId(session);
        if (userId != null && userMapper != null) {
            try {
                var u = userMapper.selectById(userId);
                if (u != null && u.getUsername() != null && !u.getUsername().isBlank()) {
                    return u.getUsername();
                }
            } catch (RuntimeException e) {
                // 查不到账号不该让整条消息失败：退回微信标识，记忆少命中一条而已
                log.debug("按系统账号 {} 取登录名失败，退回微信标识：{}", userId, e.getMessage());
            }
        }
        return session.getExternalUserId();
    }

    /** 处理结果。 */
    public record Handled(boolean duplicate, boolean sent, String reply,
                          String sessionKey, boolean identityInferred, String error) {
    }

    /**
     * 兼容 WeClaw HTTP 模式的入口。
     *
     * <p>缺发送者标识 —— HTTP 模式只发 {@code model} 与 {@code messages}
     * （见 docs/WeClaw协议核实报告.md），所以身份只能是 INFERRED，
     * 也无法主动回推（不知道发给谁）。
     */
    @Transactional
    public Handled handle(String channelKey, String externalUserId, String externalMsgId, String text) {
        return handle(channelKey, externalUserId, externalMsgId, text, null);
    }

    /**
     * 同上，并允许带一份网关手里的历史。
     *
     * <p>WeClaw 的 HTTP 模式没有发送者标识，会话键是渠道侧推导出来的；一旦那条会话
     * 被关掉（用户点了「重新开始」）或者在会话边上换了一次，中枢这边就没有历史了。
     * 这时网关 {@code messages} 里那段对话是唯一的一份，丢掉它等于把用户前面说的话删掉。
     * 采用与否由 {@code CommandService.pickHistory} 决定（中枢有就不采用）。
     *
     * @param gatewayHistory 可为 null；调用方应已用 {@code GatewayHistory.normalize} 裁剪过
     */
    @Transactional
    public Handled handle(String channelKey, String externalUserId, String externalMsgId, String text,
                          List<LlmClient.Msg> gatewayHistory) {
        if (text == null || text.isBlank()) {
            return new Handled(false, false, null, null, false, "空消息");
        }
        ChannelIdentityService.Resolved resolved;
        try {
            resolved = identityService.resolve(channelKey, externalUserId);
        } catch (BusinessException e) {
            log.warn("渠道消息被拒：{}", e.getMessage());
            // 同 handleWithNative 的拒绝分支：把标识留下来，管理员才有地方抄。
            // HTTP 模式下 externalUserId 通常是 null，记录器会自己跳过 ——
            // 这里照传不误，宁可空转也不能在"有标识"的那条路上漏记。
            try {
                ChannelRejectRecorder recorder = rejectRecorder();
                if (recorder != null) {
                    Long cid = resolveChannelId(channelKey);
                    if (cid != null) {
                        recorder.record(cid, externalUserId, text, e.getMessage());
                    }
                }
            } catch (RuntimeException ignored) {
                log.warn("记录被拒消息失败（不影响拒绝本身）：{}", ignored.getMessage());
            }
            return new Handled(false, false, e.getMessage(), null, false, e.getMessage());
        }

        ChannelSession session = resolved.session();
        HubChannel channel = resolved.channel();
        if (isDuplicate(session, externalMsgId)) {
            return new Handled(true, false, null, session.getSessionKey(), resolved.inferred(), null);
        }

        saveInbound(session.getId(), externalMsgId, text, "WECLAW");
        sessionMapper.bumpMessage(session.getId());

        String reply;
        String error = null;
        try {
            reply = routeOrChat(session, text, List.of(), gatewayHistory);
        } catch (RuntimeException e) {
            error = e.getMessage();
            reply = fallbackReply(e);
            log.error("处理微信消息失败：session={}", session.getSessionKey(), e);
        }
        reply = ensureNotEmpty(reply);

        boolean sent = false;
        if (resolved.inferred()) {
            log.warn("HTTP 模式未携带发送者标识，无法主动回推消息。"
                    + "回复内容已落库，会随本次 HTTP 响应返回给网关。");
            // 用 recordSkipped 而不是传 null 给 recordOutbound：
            // 这条消息是"按设计不发"，不是"发了失败"。混成 FAILED 会让
            // 消息回放里一片红色，排查时指向不存在的通道故障。
            sendService.recordSkipped(session.getId(), reply,
                    "WeClaw HTTP 模式不带发送者标识，无法主动回推；"
                            + "回复已随本次 HTTP 响应返回给网关");
        } else {
            ChannelSendService.SendResult sendResult =
                    sendService.sendText(channel, resolved.externalUserId(), reply);
            sent = sendResult.ok();
            sendService.recordOutbound(session.getId(), reply, sendResult);
        }
        sessionMapper.bumpMessage(session.getId());

        return new Handled(false, sent, reply, session.getSessionKey(), resolved.inferred(), error);
    }

    /**
     * 自研 iLink 通道的入口。
     *
     * <p><b>与 HTTP 模式的本质差别</b>：这里有真实的 {@code fromUserId}，
     * 所以会话能按人真正隔离（IDENTIFIED），也能主动回推（知道发给谁）。
     *
     * <p>{@code contextToken} 必须原样保存并在回复时带回 —— 那是微信判定
     * "能不能给你发"的依据，缺了会被拒。
     *
     * @param channelId    渠道 ID
     * @param fromUserId   发送者（微信 user_id）← 关键
     * @param toUserId     接收者（机器人自己）
     * @param contextToken 回消息时必须带回
     * @param externalMsgId message_id，用于去重
     * @param botToken     发消息用的凭据
     * @param baseUrl      微信接口基址（登录时返回的）
     * @param botId        机器人 ID，发消息时作为 from_user_id
     */
    @Transactional
    public Handled handleWithNative(Long channelId, String fromUserId, String toUserId,
                                    String contextToken, String externalMsgId, String text,
                                    String botToken, String baseUrl, String botId) {
        return handleWithNative(channelId, fromUserId, toUserId, contextToken, externalMsgId,
                text, List.of(), botToken, baseUrl, botId);
    }

    /**
     * 带图片的版本。
     *
     * <p>纯图片消息的 {@code text} 只有 {@code "[图片]"} 这类占位，光看文本无法判断
     * 用户到底要什么，所以<b>带图时即便文本为空也要处理</b> —— 老实现里空文本直接
     * 返回"空消息"，用户发了张图就石沉大海。
     *
     * @param imageDataUrls 已解密并转码的图片，形如 {@code data:image/jpeg;base64,...}
     */
    @Transactional
    public Handled handleWithNative(Long channelId, String fromUserId, String toUserId,
                                    String contextToken, String externalMsgId, String text,
                                    List<String> imageDataUrls,
                                    String botToken, String baseUrl, String botId) {
        boolean hasImages = imageDataUrls != null && !imageDataUrls.isEmpty();
        if ((text == null || text.isBlank()) && !hasImages) {
            return new Handled(false, false, null, null, false, "空消息");
        }
        String body = text == null ? "" : text;

        ChannelIdentityService.Resolved resolved;
        try {
            // 这里传的是真实发送者标识，identityService 会标记为 IDENTIFIED
            resolved = identityService.resolveById(channelId, fromUserId);
        } catch (BusinessException e) {
            log.warn("微信消息被拒（{}）：{}", fromUserId, e.getMessage());
            // 先把标识记下来，再回话。
            //
            // 顺序很重要：这段代码跑在外层事务里，而此刻事务已经被标成
            // rollback-only（拒绝异常穿过了内层 @Transactional 边界），
            // 在本事务里写什么都会被回滚掉。ChannelRejectRecorder 用
            // REQUIRES_NEW 另开事务，所以它能写进去。
            //
            // 记这条的目的很具体：白名单要填对方的微信标识，而对方自己
            // 也不知道那串是什么。不记下来，管理员就只能等对方把手机上的
            // 提示念过来 —— 后台页面上什么都看不到。
            //
            // 注意 try/catch 的位置：REQUIRES_NEW 的事务**提交发生在代理边界**，
            // 也就是 record() 返回之后。提交阶段抛出的异常（死锁、连接断）
            // 不会经过 record() 内部的 catch —— 它会直接冒到这里。所以
            // 外面还得再包一层，否则记录失败会把"回用户一句话"也带走。
            try {
                ChannelRejectRecorder recorder = rejectRecorder();
                if (recorder != null) {
                    recorder.record(channelId, fromUserId, body, e.getMessage());
                }
            } catch (RuntimeException ignored) {
                log.warn("记录被拒消息失败（不影响拒绝本身）：{}", ignored.getMessage());
            }
            // 被拒也要尽可能告知对方 —— 否则用户以为系统坏了会反复试。
            // 收件人是 fromUserId（发消息的人），不是 toUserId（机器人自己）。
            trySendNative(botToken, baseUrl, botId, fromUserId, contextToken, e.getMessage());
            return new Handled(false, false, e.getMessage(), null, false, e.getMessage());
        }

        ChannelSession session = resolved.session();
        // context_token 要落到会话上，供后续回推用。
        //
        // 回复目标**只认发消息的人**（fromUserId），不认 toUserId ——
        // toUserId 是机器人自己，回复发过去只会发给自己。这里曾经存的是
        // toUserId，结果每条回复都发给了机器人自己，用户那边永远收不到。
        if (contextToken != null && !contextToken.isBlank()) {
            session.setContextToken(contextToken);
        }
        if (fromUserId != null && !fromUserId.isBlank()) {
            session.setReplyTo(fromUserId);
        }
        sessionMapper.updateById(session);

        if (isDuplicate(session, externalMsgId)) {
            return new Handled(true, false, null, session.getSessionKey(), false, null);
        }

        saveInbound(session.getId(), externalMsgId, body, "NATIVE");
        sessionMapper.bumpMessage(session.getId());

        String reply;
        String error = null;
        try {
            reply = routeOrChat(session, body, imageDataUrls);
        } catch (RuntimeException e) {
            error = e.getMessage();
            reply = fallbackReply(e);
            log.error("处理微信消息失败：session={}", session.getSessionKey(), e);
        }
        reply = ensureNotEmpty(reply);

        // 自研通道能主动回推。接收方永远是「发这条消息的人」。
        //
        // 这里优先用本次消息的 fromUserId，而不是库里存的 replyTo：
        // 库里可能还留着历史写入的错误值（曾经存成机器人自己），
        // 只改写入端的话旧会话会一直踩这个坑。本次消息的发送者
        // 才是唯一可靠的接收人。
        // 微信 sendmessage 的语义是 from=自己（机器人的 botId）to=对方，
        // botId 由 trySendNative 作为 from 填。
        String target = fromUserId != null && !fromUserId.isBlank()
                ? fromUserId : session.getReplyTo();
        // 返回失败原因而不是 boolean：日志会轮转，用户事后只看到
        // "发送失败，见服务端日志"却查不到原因，等于没记录。
        String sendError = trySendNative(botToken, baseUrl, botId, target, contextToken, reply);
        boolean ok = sendError == null;

        ChannelSendService.SendResult sr = ok
                ? new ChannelSendService.SendResult(true, false, null, null)
                : new ChannelSendService.SendResult(false, false, sendError, null);
        sendService.recordOutbound(session.getId(), reply, sr);
        sessionMapper.bumpMessage(session.getId());

        return new Handled(false, ok, reply, session.getSessionKey(), false,
                error != null ? error : sendError);
    }

    /**
     * 通过 iLink 协议发消息。
     *
     * <p>注意 {@code botId} 是**机器人自己**，作为协议的 from_user_id；
     * {@code toUserId} 是对方（发消息给我们的人）。这是微信 sendmessage
     * 的方向语义 —— 两个都填机器人自己的话，微信会直接回
     * {@code {"ret":-2,"errmsg":"prepare failed"}}。
     *
     * <p>返回失败原因而不是 boolean：用户看到"发送失败，见服务端日志"时
     * 日志可能已经轮转掉了，把原因写进 hub_message.send_error 才能事后查。
     */
    private String trySendNative(String botToken, String baseUrl, String botId,
                                 String toUserId, String contextToken, String text) {
        if (botToken == null || botToken.isBlank()) {
            log.warn("缺少 botToken，无法发送消息");
            return "缺少 botToken（凭据可能已失效，请重新扫码）";
        }
        if (toUserId == null || toUserId.isBlank()) {
            log.warn("缺少接收方 toUserId，无法发送消息");
            return "不知道回复给谁：这条消息没带发送者标识";
        }
        try {
            ILinkClient client = new ILinkClient(baseUrl, botToken);
            // clientId 复用同一个值，保证重试不会产生重复消息
            String clientId = UUID.randomUUID().toString();
            ILinkTypes.SendMessageResponse r = client.sendText(
                    resolveBotId(botId, botToken), toUserId, text, contextToken, clientId);
            if (!r.ok()) {
                log.warn("微信 sendmessage 返回失败：ret={} errmsg={}", r.ret(), r.errmsg());
                return "微信拒绝发送（ret=" + r.ret() + "：" + r.errmsg() + "）";
            }
            return null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("发送微信消息失败：{}", e.getMessage());
            return "网络错误：" + e.getMessage();
        } catch (RuntimeException e) {
            log.warn("发送微信消息异常：{}", e.getMessage(), e);
            return "发送异常：" + e.getMessage();
        }
    }

    /** botId 为空时不能瞎猜：发出去的消息没有来源，对方那边会显示异常。 */
    private String resolveBotId(String botId, String botToken) {
        if (botId != null && !botId.isBlank()) {
            return botId;
        }
        // botId 理论上登录时就该有。没有说明凭据不完整，硬发会得到
        // prepare failed 这种看不出原因的错误，不如提前返回空串让调用方失败。
        String fallback = parseBotIdFromToken(botToken);
        if (fallback != null) {
            log.warn("凭据里没有 botId，已从 token 推断：{}", fallback);
            return fallback;
        }
        log.warn("缺少 botId 且无法从 token 推断，请重新扫码登录");
        return "";
    }

    /**
     * 从 botToken 里兜底解析 botId。
     *
     * <p>登录返回的 token 形如 {@code <botId>:<随机串>}，前半段就是 botId。
     * 只在数据库字段缺失时用，不替代正常取值。
     */
    private String parseBotIdFromToken(String botToken) {
        if (botToken == null) {
            return null;
        }
        int i = botToken.indexOf(':');
        if (i <= 0) {
            return null;
        }
        String head = botToken.substring(0, i);
        return head.contains("@") ? head : null;
    }

    private boolean isDuplicate(ChannelSession session, String externalMsgId) {
        if (externalMsgId == null || externalMsgId.isBlank()) {
            return false;
        }
        int dup = messageMapper.countByExternalId(session.getId(), externalMsgId);
        if (dup > 0) {
            log.info("重复消息已忽略：session={} msgId={}", session.getSessionKey(), externalMsgId);
            return true;
        }
        return false;
    }

    private void saveInbound(Long sessionId, String externalMsgId, String text, String transport) {
        HubMessage m = new HubMessage();
        m.setSessionId(sessionId);
        m.setDirection(HubMessage.DIR_IN);
        m.setExternalMsgId(externalMsgId);
        m.setContentType(HubMessage.TYPE_TEXT);
        boolean truncated = text.length() > HubMessage.MAX_CONTENT;
        m.setContent(truncated ? text.substring(0, HubMessage.MAX_CONTENT) : text);
        m.setTruncated(truncated ? 1 : 0);
        m.setSendStatus(HubMessage.SEND_SENT);
        m.setTransport(transport);
        try {
            messageMapper.insert(m);
        } catch (RuntimeException e) {
            // 并发下同一条消息两个线程同时进来，唯一键会挡掉后一个。
            // 这不是错误，是幂等生效。
            log.info("入站消息落库冲突（可能并发重复）：{}", e.getMessage());
        }
    }

    private static String fallbackReply(RuntimeException e) {
        // 不写具体名字：这里是静态兜底，拿不到"发消息那个人"的 AI 叫什么，
        // 写死一个名字会让改了名的人以为消息被别人的助手处理了。
        return "处理你的消息时出错了：" + safeMessage(e)
                + "\n\n如果是模型调用失败，请检查「跟你的 AI 说话 → 我的大模型」里的接入点是否可用。";
    }

    private static String ensureNotEmpty(String reply) {
        return reply == null || reply.isBlank()
                ? "（AI 没有给出回复。这通常是模型返回了空内容，请检查接入点配置）"
                : reply;
    }

    /** 把异常转成一句人话，不要把整段堆栈丢给微信用户。 */
    private static String safeMessage(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) {
            return e.getClass().getSimpleName();
        }
        String t = m.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }

    /** 渠道概况，给管理页。 */
    public Map<String, Object> overview(String channelKey) {
        return identityService.overview(channelKey);
    }

    /** 网关连通性检查（只读，不会真的发消息）。 */
    public ChannelSendService.HealthResult checkGateway(String channelKey) {
        Map<String, Object> ov = identityService.overview(channelKey);
        if (!Boolean.TRUE.equals(ov.get("configured"))) {
            return new ChannelSendService.HealthResult(false, "渠道未配置");
        }
        String url = (String) ov.get("gatewayUrl");
        HubChannel fake = new HubChannel();
        fake.setChannelKey((String) ov.get("channelKey"));
        fake.setGatewayUrl(url);
        return sendService.checkGateway(fake);
    }

    /** 供接口层用：把错误码翻译成给用户的中文。 */
    public static BusinessException unauthorized(String msg) {
        return new BusinessException(ErrorCode.CHANNEL_UNAUTHORIZED, msg);
    }
}
