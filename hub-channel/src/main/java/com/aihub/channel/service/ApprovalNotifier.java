package com.aihub.channel.service;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.wechat.ILinkClient;
import com.aihub.channel.wechat.ILinkTypes;
import com.aihub.common.ApprovalRequestedEvent;
import com.aihub.task.entity.HubTask;
import com.aihub.task.mapper.HubTaskMapper;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 建了审批单就喊一声。
 *
 * <p><b>为什么必须有这个</b>：审批挂起是"整个流程停住"的状态 —— Agent 不往下走、
 * 任务不往下走，而此前唯一的痕迹是库里多一行。人不主动打开审批页就永远不知道。
 * 实测 27 张单全靠事后翻页才发现，最长的一张挂了十几小时。
 *
 * <p><b>为什么走微信而不是只靠网页红点</b>：这个系统的日常入口是微信。
 * 红点只在他打开电脑时才有用，而任务卡住的时候他多半不在电脑前。
 * 两条路都要有：微信负责"叫你"，红点负责"你回来时还看得见"。
 *
 * <p><b>为什么异步</b>：发送要走网络，几秒都可能。同步发会把建单这条链路拖住，
 * 而建单发生在 Agent 等权限回复的关键路径上 —— 拖住它等于把 Agent 卡住。
 */
@Service
public class ApprovalNotifier {

    private static final Logger log = LoggerFactory.getLogger(ApprovalNotifier.class);

    private final HubTaskMapper taskMapper;
    private final ChannelSessionMapper sessionMapper;
    private final HubChannelMapper channelMapper;
    private final ChannelCredentialMapper credentialMapper;
    private final ChannelSendService sendService;

    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalNotifier(HubTaskMapper taskMapper,
                            ChannelSessionMapper sessionMapper,
                            HubChannelMapper channelMapper,
                            ChannelCredentialMapper credentialMapper,
                            ChannelSendService sendService) {
        this.taskMapper = taskMapper;
        this.sessionMapper = sessionMapper;
        this.channelMapper = channelMapper;
        this.credentialMapper = credentialMapper;
        this.sendService = sendService;
    }

    @Async
    @EventListener
    public void onApprovalRequested(ApprovalRequestedEvent e) {
        try {
            notify(e);
        } catch (RuntimeException ex) {
            // 通知失败绝不能影响建单：那张单已经在库里，人在网页上还能看到
            log.warn("审批单 {} 的微信通知没发出去：{}", e.approvalNo(), ex.getMessage());
        }
    }

    private void notify(ApprovalRequestedEvent e) {
        if (e.taskId() == null) {
            // 人工在审批页手工建的单：发起人就是人自己，他刚建完，不用再通知他
            return;
        }
        HubTask task = taskMapper.selectById(e.taskId());
        if (task == null || task.getConversationId() == null) {
            // 网页端建的任务或任务中心手工建的：没有微信会话可发。
            // 网页那边靠侧栏红点与弹窗提示，这里不重复。
            return;
        }
        ChannelSession session = sessionMapper.selectById(task.getConversationId());
        if (session == null) {
            log.warn("审批单 {} 关联的任务 {} 有会话 id {} 但查不到会话，跳过通知",
                    e.approvalNo(), e.taskNo(), task.getConversationId());
            return;
        }
        String text = render(e, task);
        send(session, text, e.approvalNo());
    }

    /**
     * 文案。
     *
     * <p>三件事必须说清，缺一件人就只能猜：<b>哪个任务</b>停住了、
     * <b>要你决定什么</b>、<b>不批会怎样</b>。
     *
     * <p>不写命令原文：微信里一屏放不下，而且这类命令动辄上百字符，
     * 人看一眼也判断不出重点 —— 详情在审批页。
     */
    private String render(ApprovalRequestedEvent e, HubTask task) {
        StringBuilder sb = new StringBuilder();
        sb.append("⏸ 有一件事等你点头\n\n");
        sb.append("任务 ").append(e.taskNo() == null ? task.getTaskNo() : e.taskNo());
        if (task.getTitle() != null && !task.getTitle().isBlank()) {
            sb.append(" · ").append(abbreviate(task.getTitle(), 40));
        }
        sb.append("\n");
        if (e.title() != null && !e.title().isBlank()) {
            sb.append("要做的是：").append(abbreviate(e.title(), 80)).append("\n");
        }
        String risk = riskWord(e.riskLevel());
        if (risk != null) {
            sb.append("影响面：").append(risk).append("\n");
        }
        sb.append("\nAgent 停在这里等你，不批它不会往下走。");
        sb.append("30 分钟内没处理会自动过期。\n");
        sb.append("打开「审批中心」看完整命令并批准/驳回：");
        sb.append("/approvals");
        return sb.toString();
    }

    /**
     * 风险等级翻译成人话。用的是"会影响到什么"，不是"系统怎么分级的"。
     *
     * <p>这里刻意写字符串字面量而不是引用 {@code Approval.RISK_*}：
     * hub-channel 不依赖 hub-approval（依赖方向是 approval → channel 的监听者，
     * 而 channel 已经依赖 task）。为了四个常量把整条依赖链反过来不值得。
     * 代价是等级改名时这里要跟着改 —— 事件里传的就是这四个词，脱钩会有测试兜住。
     */
    private static String riskWord(String level) {
        if (level == null) {
            return null;
        }
        return switch (level) {
            case "LOW" -> "只动当前工作区，能回滚";
            case "MEDIUM" -> "会改动本机环境（容器、服务、端口）";
            case "HIGH" -> "删掉的东西找不回来";
            case "CRITICAL" -> "会影响到本机之外（推代码、发版、动数据库、越过工作目录）";
            default -> null;
        };
    }

    /** 发送：与 {@link TaskOutcomeNotifier} 同一套分流（NATIVE 走 iLink，WECLAW 走网关）。 */
    private void send(ChannelSession session, String text, String approvalNo) {
        HubChannel channel = channelMapper.selectById(session.getChannelId());
        if (channel == null) {
            log.warn("审批单 {} 的渠道 {} 不存在，无法通知", approvalNo, session.getChannelId());
            return;
        }
        if (channel.nativeTransport()) {
            ChannelCredential cred = credentialMapper.selectByChannel(channel.getId());
            if (cred == null) {
                log.warn("审批单 {} 通知失败：渠道 {} 没有有效凭据（可能未扫码登录）",
                        approvalNo, channel.getChannelKey());
                return;
            }
            String err = sendNative(cred, session, text, approvalNo);
            sendService.recordOutbound(session.getId(), text,
                    new ChannelSendService.SendResult(err == null, false, err, null));
            if (err == null) {
                sessionMapper.bumpMessage(session.getId());
            }
            return;
        }
        String to = session.getExternalUserId();
        ChannelSendService.SendResult r = sendService.sendText(channel, to, text);
        sendService.recordOutbound(session.getId(), text, r);
        if (r.ok()) {
            sessionMapper.bumpMessage(session.getId());
        } else {
            log.warn("审批单 {} 通知走网关失败：{}", approvalNo, r.reason());
        }
    }

    private String sendNative(ChannelCredential cred, ChannelSession session,
                              String text, String approvalNo) {
        // 接收方优先 externalUserId，replyTo 只兜底 —— 顺序反了会把通知发给机器人自己
        // （TaskOutcomeNotifier 那边踩过：用户永远等不到结果）
        String to = session.getExternalUserId();
        if (to == null || to.isBlank()) {
            to = session.getReplyTo();
        }
        if (to == null || to.isBlank()) {
            return "会话没有可用的接收方标识";
        }
        if (cred.getBotId() == null || cred.getBotId().isBlank()) {
            return "凭据缺 bot_id（请重新扫码登录）";
        }
        try {
            ILinkClient client = new ILinkClient(cred.getBaseUrl(), cred.getBotToken());
            ILinkTypes.SendMessageResponse r = client.sendText(
                    cred.getBotId(), to, text, session.getContextToken(),
                    UUID.randomUUID().toString());
            if (!r.ok()) {
                return "微信拒绝发送（ret=" + r.ret() + "：" + r.errmsg() + "）";
            }
            log.info("审批单 {} 的通知已推回微信：{}", approvalNo, to);
            return null;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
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
}
