package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.wechat.ILinkClient;
import com.aihub.channel.wechat.ILinkTypes;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.event.TaskOutcomeEvent;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 任务结束后把结果推回微信。
 *
 * <p><b>这是闭环的最后一节</b>。之前任务跑完只是库里多了一条 SUCCESS，
 * 微信那头永远等不到下文 —— 用户唯一的办法是回电脑上打开页面看。
 * 需求要求"完成后主动回报"，所以这一跳必须存在。
 *
 * <p><b>为什么用 {@code @EventListener} 而不是让 dispatcher 直接调发送</b>：
 * hub-task 不能依赖 hub-channel（channel 已经依赖 task，反过来就是环）。
 * 事件让依赖保持单向，且 dispatcher 不必知道"怎么发微信"这种细节。
 *
 * <p><b>为什么 {@code @Async}</b>：发送要走网络（微信接口可能要几秒）。
 * 同步发会让 dispatcher 的工作线程被发送拖住，一个任务收尾慢几秒，
 * 而且发送失败还会污染任务状态。异步之后，发送是"尽力而为"的旁路。
 */
@Service
public class TaskOutcomeNotifier {

    private static final Logger log = LoggerFactory.getLogger(TaskOutcomeNotifier.class);

    private final ChannelSessionMapper sessionMapper;
    private final HubChannelMapper channelMapper;
    private final ChannelCredentialMapper credentialMapper;
    private final ChannelSendService sendService;

    /**
     * 写回对话上下文用。
     *
     * <p>可以为 null（单测手工 new 时不传）—— 为 null 就不写回，
     * 而不是让构造函数在测试里炸掉。写回是"让小明记得自己派过活"，
     * 缺了它回报照发，只是下一轮它会不认账。
     */
    private final com.aihub.system.conversation.ConversationService conversation;

    /** 网页对话派出去的任务关联，可为 null（单测）。 */
    private final WebTaskLink webTaskLink;

    /**
     * 老签名的构造器：四个参数，不写回对话上下文。
     *
     * <p>保留它是因为 {@code TaskOutcomeNotifierTest} 等既有用例按四参构造；
     * 而且 {@code hub-channel} 的某些装配场景（比如只做发送的桩件）不需要上下文。
     */
    public TaskOutcomeNotifier(ChannelSessionMapper sessionMapper,
                               HubChannelMapper channelMapper,
                               ChannelCredentialMapper credentialMapper,
                               ChannelSendService sendService) {
        this(sessionMapper, channelMapper, credentialMapper, sendService, null, null);
    }

    /**
     * 全参构造器。
     *
     * <p><b>必须加 {@code @Autowired}</b>：类里两个构造器时 Spring 需要一个
     * 明确的注入点，否则启动报 {@code No default constructor found} ——
     * 编译期全绿、单测全绿，只有真正启动才炸（本项目已踩过一次）。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public TaskOutcomeNotifier(ChannelSessionMapper sessionMapper,
                               HubChannelMapper channelMapper,
                               ChannelCredentialMapper credentialMapper,
                               ChannelSendService sendService,
                               com.aihub.system.conversation.ConversationService conversation,
                               WebTaskLink webTaskLink) {
        this.sessionMapper = sessionMapper;
        this.channelMapper = channelMapper;
        this.credentialMapper = credentialMapper;
        this.sendService = sendService;
        this.conversation = conversation;
        this.webTaskLink = webTaskLink;
    }

    @Async
    @EventListener
    public void onTaskOutcome(TaskOutcomeEvent e) {
        if (!e.hasConversation()) {
            // Web 端建的纯任务不往微信发。但网页对话里"小明自己派出去的活"
            // 要能回到那个对话里 —— 否则用户问"盘点结果呢"它答不上来。
            // 这条关联由 DispatchTool 在建任务时记进 WebTaskLink。
            recordIntoWebContext(e);
            return;
        }
        try {
            ChannelSession session = sessionMapper.selectById(e.conversationId());
            if (session == null) {
                log.warn("任务 {} 的渠道会话 {} 不存在，跳过回报", e.taskNo(), e.conversationId());
                return;
            }
            String text = render(e);
            // 先写回对话，再发微信。
            //
            // 顺序不能反：发送要走网络（可能几秒、可能失败），而回写是本地库操作。
            // 先发后写的话，发送失败就直接 return 了（下面 catch 里），
            // 于是"任务结果"这条信息既没发出去、也没进上下文 —— 两头落空。
            //
            // 更根本的理由见 recordIntoContext 的注释：不写回，小明下一轮就不知道
            // 自己派过这个活、它成没成。
            recordIntoContext(session, text);
            send(session, text, e.taskNo());
        } catch (RuntimeException ex) {
            // 回报失败绝不能影响任务本身的收尾
            log.warn("回报任务 {} 结果失败：{}", e.taskNo(), ex.getMessage());
        }
    }

    /**
     * 把结果写回"网页对话"的上下文。
     *
     * <p><b>这是之前断了的那条链</b>：实测问「DIEWEI 做到什么程度了」，
     * 小明正确派出了 TASK-10107 并告诉用户"结果会自动回到这个对话"，
     * 但 {@code hub_task.conversation_id} 是 NULL（那是微信会话 id），
     * 于是 {@code onTaskOutcome} 一进来就 return，任务跑完了
     * {@code hub_conversation_message} 里一个字都没有。
     * 用户刷新聊天页只看到自己那句话，再问一遍只能说不知道 ——
     * 而它明明几分钟前才派出去过。
     *
     * <p>写回时<b>必须带 taskNo</b>：用户下一句往往会问"TASK-10107 改了哪些文件"，
     * 历史里有任务号，模型才对得上号。
     */
    private void recordIntoWebContext(TaskOutcomeEvent e) {
        if (conversation == null || webTaskLink == null) {
            return;
        }
        WebTaskLink.Link link = webTaskLink.take(e.taskId());
        if (link == null) {
            // 不是网页对话派出来的任务（例如任务中心手工建的），不写回
            return;
        }
        try {
            String text = render(e);
            com.aihub.system.conversation.HubConversation conv = conversation.openActive(
                    link.sessionKey(), link.userId(),
                    com.aihub.system.conversation.HubConversation.CHANNEL_WEB);
            if (conv == null) {
                return;
            }
            conversation.appendAssistant(conv, text, 0, 0);
            log.info("任务 {} 的结果已写回网页对话 {}", e.taskNo(), link.sessionKey());
        } catch (RuntimeException ex) {
            log.warn("任务 {} 结果写回网页对话失败（sessionKey={}）：{}",
                    e.taskNo(), link.sessionKey(), ex.getMessage());
        }
    }

    /**
     * 把这次回报写进 LLM 对话历史。
     *
     * <p><b>不写会怎样（这是体检抓到的 S4）</b>：任务跑完，微信收到"任务 TASK-10018
     * 已完成"，但 {@code hub_conversation_message} 里一条记录都没有。
     * 于是用户下一句问"TASK-10018 到底改了哪些文件"，小明答
     * 「我这边没有 TASK-10018 的记录，看不到它改了哪些文件」——
     * 它没说谎：在它的上下文里，这个任务从来没有发生过。
     *
     * <p>实测证据：数据库里 8 条任务回报推送（{@code hub_message} 里
     * {@code content LIKE '%任务 TASK%'}）对应的 {@code hub_conversation_message}
     * 里 {@code role='assistant' AND content LIKE '%任务 TASK%'} 计数为 <b>0</b>。
     * 也就是说这条链路从来没有通过。
     *
     * <p><b>为什么记成 assistant 而不是 system</b>：从模型的角度看，
     * 这段话是"我（小明）刚刚告诉用户的话"。记成 assistant，下一轮它读历史时
     * 会自然地把它当成自己说过的话，并据此回答"我刚才说过了"；
     * 记成 system 则像是系统在给它下指令，措辞上会别扭。
     *
     * <p>为什么 token 数记 0：这段不是模型生成的，没有真实的 usage。
     * 记 0 而不是 null，是为了让"这一条不占模型费用"在统计上显式可见。
     */
    private void recordIntoContext(ChannelSession session, String text) {
        if (conversation == null) {
            // 单测里手工 new 的实例没有这个依赖，正常情形
            return;
        }
        String sessionKey = session.getSessionKey();
        if (sessionKey == null || sessionKey.isBlank()) {
            log.warn("会话 {} 没有 sessionKey，任务回报无法写回对话上下文", session.getId());
            return;
        }
        try {
            // openActive 而不是新建：正常情况下这个会话已经有一条活跃对话
            // （用户说话时建的）。没有则说明从未对话过 —— 此时不硬开一条空的，
            // 因为没有对话可回写，咨询上下文本来就不存在。
            com.aihub.system.conversation.HubConversation conv = conversation.openActive(
                    sessionKey, session.getUserId(),
                    com.aihub.system.conversation.HubConversation.CHANNEL_WECHAT);
            if (conv == null) {
                return;
            }
            conversation.appendAssistant(conv, text, 0, 0);
        } catch (RuntimeException ex) {
            // 写上下文失败不该影响发送：用户至少还能收到微信
            log.warn("任务回报写回对话上下文失败（sessionId={}）：{}",
                    session.getId(), ex.getMessage());
        }
    }

    /**
     * 生成给用户看的话。
     *
     * <p>文案原则来自需求的诚实性要求："不支持的任务必须明确告诉用户原因，
     * 不得假装执行成功"。所以失败一定要说清原因，成功也把编译/测试结论如实带上，
     * 不能只说一句"已完成"。
     */
    private String render(TaskOutcomeEvent e) {
        String st = TaskStatus.normalize(e.status());
        StringBuilder sb = new StringBuilder();
        sb.append("任务 ").append(e.taskNo()).append(" ");
        if (e.agentName() != null && !e.agentName().isBlank()) {
            sb.append("（").append(e.agentName()).append("）");
        }
        sb.append(" · ").append(abbreviate(e.title(), 40)).append("\n\n");

        switch (st) {
            case TaskStatus.SUCCESS -> {
                sb.append("✅ 已完成并通过验收。\n");
                if (e.summary() != null && !e.summary().isBlank()) {
                    sb.append(shorten(e.summary(), 1200));
                }
            }
            case TaskStatus.FAILED -> {
                sb.append("❌ 没有做成。\n");
                sb.append(e.error() == null || e.error().isBlank()
                        ? "原因：执行失败，详细日志请在任务中心查看。"
                        : shorten(e.error(), 1200));
            }
            case TaskStatus.CANCELLED -> sb.append("已取消。");
            default -> sb.append("当前状态：").append(TaskStatus.label(st));
        }
        return sb.toString();
    }

    /** 按渠道的传输方式发送：NATIVE 走 iLink，WECLAW 走网关 HTTP。 */
    private void send(ChannelSession session, String text, String taskNo) {
        HubChannel channel = channelMapper.selectById(session.getChannelId());
        if (channel == null) {
            log.warn("任务 {} 的渠道 {} 不存在，无法回报", taskNo, session.getChannelId());
            // 同样要留记录，否则这次结果彻底丢了
            sendService.recordOutbound(session.getId(), text,
                    new ChannelSendService.SendResult(false, false,
                            "渠道 " + session.getChannelId() + " 不存在", null));
            return;
        }

        if (channel.nativeTransport()) {
            ChannelCredential cred = credentialMapper.selectByChannel(channel.getId());
            if (cred == null) {
                log.warn("任务 {} 回报失败：渠道 {} 没有有效凭据（可能未扫码登录）", taskNo, channel.getChannelKey());
                // 也要落库：不然这次回报等于彻底消失，用户在页面上什么都看不到
                sendService.recordOutbound(session.getId(), text,
                        new ChannelSendService.SendResult(false, false,
                                "渠道没有有效凭据，请重新扫码登录", null));
                return;
            }
            String err = sendNative(cred, session, text, taskNo);
            sendService.recordOutbound(session.getId(),
                    text,
                    new ChannelSendService.SendResult(err == null, false, err, null));
            sessionMapper.bumpMessage(session.getId());
            return;
        }

        // WECLAW 模式：网关按 user_id 投递
        String to = session.getExternalUserId();
        ChannelSendService.SendResult r = sendService.sendText(channel, to, text);
        sendService.recordOutbound(session.getId(), text, r);
        sessionMapper.bumpMessage(session.getId());
        if (!r.ok()) {
            log.warn("任务 {} 回报走网关失败：{}", taskNo, r.reason());
        }
    }

    /**
     * 发任务结果回微信。成功返回 {@code null}，失败返回**具体原因**。
     *
     * <p>不返回 boolean 是刻意的：用户看到"发送失败"时往往已经过了几小时，
     * 日志早轮转掉了。原因必须写进 {@code hub_message.send_error} 才能事后追。
     */
    private String sendNative(ChannelCredential cred, ChannelSession session, String text, String taskNo) {
        // 接收方优先取 externalUserId（这条会话真正的那个人），replyTo 只作兜底。
        //
        // 顺序不能反：库里 replyTo 存过历史脏值（曾经被写成机器人自己的 id），
        // 反过来用会把汇报发回给机器人，用户那边永远等不到结果 ——
        // 这正是 WeChatInboundService.handleWithNative 已经踩过并修掉的坑。
        String to = session.getExternalUserId();
        if (to == null || to.isBlank()) {
            to = session.getReplyTo();
        }
        if (to == null || to.isBlank()) {
            log.warn("任务 {} 回报失败：会话 {} 没有可用的接收方标识", taskNo, session.getId());
            return "会话没有可用的接收方标识（该会话可能来自 WeClaw 模式）";
        }
        if (cred.getBotId() == null || cred.getBotId().isBlank()) {
            log.warn("任务 {} 回报失败：凭据缺 bot_id，请重新扫码登录", taskNo);
            return "凭据缺 bot_id（请重新扫码登录）";
        }
        try {
            ILinkClient client = new ILinkClient(cred.getBaseUrl(), cred.getBotToken());
            ILinkTypes.SendMessageResponse r = client.sendText(
                    cred.getBotId(), to, text, session.getContextToken(), UUID.randomUUID().toString());
            if (!r.ok()) {
                log.warn("任务 {} 回报被微信拒绝：ret={} errmsg={}", taskNo, r.ret(), r.errmsg());
                return "微信拒绝发送（ret=" + r.ret() + "：" + r.errmsg() + "）";
            }
            log.info("任务 {} 结果已推回微信：{}", taskNo, to);
            return null;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("任务 {} 回报发送异常：{}", taskNo, ex.getMessage());
            return "网络错误：" + ex.getMessage();
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /**
     * 长报告截断。
     *
     * <p>不直接砍在中间：微信消息有长度上限，超了会被拒或显示不全。
     * 这里保留头尾——头部是结论，尾部通常是最有用的报错行。
     */
    private static String shorten(String s, int max) {
        String t = s.replaceAll("\n{3,}", "\n\n").trim();
        if (t.length() <= max) {
            return t;
        }
        int head = (int) (max * 0.7);
        int tail = max - head;
        return t.substring(0, head) + "\n……\n" + t.substring(t.length() - tail);
    }
}
