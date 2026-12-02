package com.aihub.channel.wechat;

import com.aihub.channel.entity.ChannelCredential;
import com.aihub.channel.entity.ChannelSession;
import com.aihub.channel.entity.HubChannel;
import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.channel.service.WeChatInboundService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * 微信消息长轮询器。
 *
 * <p>协议（核实自 WeClaw 的 {@code ilink/client.go} 的 {@code GetUpdates}）：
 * <pre>
 * POST /ilink/bot/getupdates
 * { "get_updates_buf": "&lt;游标&gt;", "base_info": { "channel_version": "1.0.0" } }
 *   → { "ret": 0, "msgs": [...], "get_updates_buf": "&lt;新游标&gt;",
 *       "longpolling_timeout_ms": 35000 }
 * </pre>
 * 服务端会 hold 住请求最多 35 秒等新消息，所以这是**长轮询**而不是定时拉。
 *
 * <p><b>为什么游标必须落库</b>：它相当于"我读到哪了"。只放内存的话，
 * 进程一重启就会从空游标开始 —— 微信可能把一批历史消息再发一遍。
 * 虽然有 message_id 去重兜底，但会话计数、"最近消息时间"会被污染。
 *
 * <p><b>为什么用独立线程</b>：长轮询每次都阻塞 35 秒。放在 Spring 的调度线程池里
 * 会把池子占死（默认池只有 1 个线程，那样 {@code TaskDispatcher} 的任务轮询就停了）。
 * 所以这里自己起一条守护线程。
 */
@Service
public class WeChatPoller {

    private static final Logger log = LoggerFactory.getLogger(WeChatPoller.class);

    /** 出错后的退避上限。协议侧抖动时不要疯狂重试。 */
    private static final long MAX_BACKOFF_MS = 60_000L;

    private final ChannelCredentialMapper credentialMapper;
    private final ChannelSessionMapper sessionMapper;
    private final HubChannelMapper channelMapper;
    private final WeChatInboundService inboundService;
    private final WeChatMediaDownloader downloader;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread worker;

    public WeChatPoller(ChannelCredentialMapper credentialMapper,
                        ChannelSessionMapper sessionMapper,
                        HubChannelMapper channelMapper,
                        WeChatInboundService inboundService,
                        WeChatMediaDownloader downloader) {
        this.credentialMapper = credentialMapper;
        this.sessionMapper = sessionMapper;
        this.channelMapper = channelMapper;
        this.inboundService = inboundService;
        this.downloader = downloader;
    }

    /**
     * 应用就绪后自动开始轮询。
     *
     * <p>用 {@code ApplicationReadyEvent} 而不是 {@code @PostConstruct}：
     * 后者在 Bean 初始化阶段跑，此时数据库连接池可能还没完全就绪。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void autoStart() {
        start();
    }

    /** 启动轮询。重复调用安全。 */
    public synchronized void start() {
        if (running.get()) {
            log.debug("微信轮询已在运行，忽略重复启动");
            return;
        }
        running.set(true);
        Thread t = new Thread(this::loop, "wechat-poller");
        t.setDaemon(true);
        worker = t;
        t.start();
        log.info("微信消息轮询已启动");
    }

    /** 停止轮询。当前这次长轮询会自然结束（最长 35 秒）。 */
    public synchronized void stop() {
        running.set(false);
        Thread t = worker;
        if (t != null) {
            t.interrupt();
        }
        worker = null;
        log.info("微信消息轮询已停止");
    }

    public boolean isRunning() {
        return running.get();
    }

    private void loop() {
        long backoff = 2000L;
        while (running.get()) {
            ChannelCredential cred = pickCredential();
            if (cred == null) {
                // 还没登录。等一会儿再看，不要刷日志。
                sleepQuietly(5000L);
                continue;
            }
            try {
                boolean gotSomething = pollOnce(cred);
                // 成功就重置退避
                backoff = 2000L;
                if (!gotSomething) {
                    // 长轮询超时属于正常（就是没新消息），不需要退避
                    continue;
                }
            } catch (TokenExpiredException e) {
                log.warn("微信凭据已失效：{}（需要重新扫码登录）", e.getMessage());
                credentialMapper.markExpired(cred.getId(), e.getMessage());
                HubChannel ch = channelMapper.selectById(cred.getChannelId());
                if (ch != null) {
                    channelMapper.updateStatus(ch.getId(), HubChannel.STATUS_ERROR,
                            "登录已失效，请重新扫码：" + e.getMessage());
                }
                sleepQuietly(3000L);
            } catch (IOException e) {
                // 网络问题：退避重试，把错误写到凭据上让页面能看到
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("微信轮询失败（{}ms 后重试）：{}", backoff, why);
                credentialMapper.updateStatus(cred.getId(), ChannelCredential.STATUS_ACTIVE, why);
                sleepQuietly(backoff);
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                // 处理某条消息时的代码异常不能让整个轮询线程死掉，
                // 否则一次脏数据就会让微信彻底收不到消息。
                log.error("处理微信消息时出错（轮询继续）", e);
                sleepQuietly(3000L);
            }
        }
        log.info("微信轮询线程已退出");
    }

    /**
     * 拉一次。
     *
     * @return true 表示这次拿到了消息（或至少完成了一次成功往返）
     */
    private boolean pollOnce(ChannelCredential cred) throws IOException, InterruptedException {
        ILinkClient client = new ILinkClient(cred.getBaseUrl(), cred.getBotToken());
        ILinkTypes.GetUpdatesResponse resp = client.getUpdates(cred.getUpdatesBuf());

        if (resp.ret() != 0) {
            // ret != 0 是业务错误。常见的是 token 失效。
            String msg = resp.errmsg() == null ? ("ret=" + resp.ret()) : resp.errmsg();
            if (resp.errcode() != null && isTokenError(resp.errcode())) {
                throw new TokenExpiredException(msg);
            }
            throw new IOException("getupdates 返回错误：" + msg);
        }

        Long maxId = cred.getLastMsgId();
        int handled = 0;
        for (ILinkTypes.WeixinMessage m : resp.msgs()) {
            if (m.messageType() != ILinkTypes.MSG_TYPE_USER) {
                // 自己的消息（机器人发的）不回环处理，否则会自我对话
                continue;
            }
            // message_id 单调递增，比游标更可靠地防重
            if (maxId != null && m.messageId() != null && m.messageId() <= maxId) {
                log.debug("跳过已处理过的消息 message_id={}", m.messageId());
                continue;
            }
            String text = extractText(m);
            // 纯图片消息的文本只有 "[图片]"；只有连占位都没有才算"没内容"。
            // 真正判断"这张图能不能读"由 collectImages 在下载失败后给出提示，
            // 不在这里抢着丢消息。
            if (text == null || text.isBlank()) {
                log.debug("消息 {} 没有可处理的文本内容，跳过", m.messageId());
            } else {
                dispatch(cred, m, text);
                handled++;
            }
            if (m.messageId() != null) {
                maxId = m.messageId();
            }
        }

        // 即使这轮没消息也把游标存下来 —— 游标会单调前进，
        // 不存的话下次还是从头问，白白多拉一遍。
        String buf = resp.getUpdatesBuf();
        if (buf != null && !buf.isBlank()) {
            credentialMapper.updatePollProgress(cred.getId(), buf, maxId);
            cred.setUpdatesBuf(buf);
            cred.setLastMsgId(maxId);
        }
        if (handled > 0) {
            log.info("处理了 {} 条微信消息", handled);
        }
        return handled > 0;
    }

    /**
     * 把协议消息交给既有的入站链路。
     *
     * <p>注意这里**传了真实的 from_user_id** —— 这是自研实现相比 WeClaw HTTP 模式
     * 最实质的好处：会话能按人真正隔离，而不是退化成"按默认用户推断"。
     */
    private void dispatch(ChannelCredential cred, ILinkTypes.WeixinMessage m, String text) {
        try {
            // 先把图取下来再进事务：下载和解密要几秒，放在 @Transactional 的
            // inbound 方法里会一直攥着数据库连接。
            int declared = countImages(m);
            List<String> images = collectImages(m);
            String base = imageOnlyText(text, images);
            // base 可能是 null（没有文本也没取到图），直接拼字符串会得到 "null"
            String body = (base == null ? "" : base) + imageHint(declared, images.size());
            // context_token 与 to_user_id 要落到会话上，回复时用
            var handled = inboundService.handleWithNative(cred.getChannelId(),
                    m.fromUserId(), m.toUserId(), m.contextToken(),
                    m.messageId() == null ? null : String.valueOf(m.messageId()),
                    body, images,
                    cred.getBotToken(), cred.getBaseUrl(), cred.getBotId());
            if (handled.duplicate()) {
                log.debug("消息 {} 重复，已忽略", m.messageId());
            }
        } catch (RuntimeException e) {
            // 单条消息处理失败不能中断整个轮询 —— 记录并继续。
            // 用户那边会收到 WeChatInboundService 内部的错误回复（如果有）。
            log.warn("处理消息 {} 失败：{}", m.messageId(), e.getMessage());
        }
    }

    /** 消息里声明了几张图（不含是否取到）。 */
    private static int countImages(ILinkTypes.WeixinMessage m) {
        if (m.itemList() == null || m.itemList().isEmpty()) {
            return 0;
        }
        int n = 0;
        for (ILinkTypes.MessageItem it : m.itemList()) {
            if (it.type() == ILinkTypes.ITEM_TYPE_IMAGE) {
                n++;
            }
        }
        return n;
    }

    /**
     * 有图没取到时，把这件事写进文本告诉模型 —— 否则模型只会看到
     * "用户发了张图"然后凭空描述，用户还以为看懂了。
     *
     * <p>全取到、或压根没图时返回空串，不污染正常文本。
     */
    static String imageHint(int declared, int got) {
        if (declared <= got) {
            return "";
        }
        if (got == 0) {
            return "\n（注意：用户发了 " + declared + " 张图片，但一张都没取到。"
                    + "请直接告诉用户这次没收到图片，不要猜测图片内容。）";
        }
        return "\n（注意：用户发了 " + declared + " 张图片，只取到 " + got
                + " 张，其余取不到。回答时只根据取到的这几张，并说明有图没收到。）";
    }

    /**
     * 把消息里的图片全部下载并转成 data URL。
     *
     * <p>一张失败不影响其他张 —— 用户发三张图，不该因为其中一张 CDN 抖动
     * 就整条消息作废。取到几张、原本有几张都会如实写进文本（见
     * {@link #imageHint}），而不是假装都拿到了。
     */
    private List<String> collectImages(ILinkTypes.WeixinMessage m) {
        if (m.itemList() == null || m.itemList().isEmpty()) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        for (ILinkTypes.MessageItem it : m.itemList()) {
            if (it.type() != ILinkTypes.ITEM_TYPE_IMAGE) {
                continue;
            }
            WeChatMediaDownloader.Image img = downloader.fetch(it.imageItem());
            if (img != null) {
                urls.add(img.dataUrl());
            }
        }
        return urls;
    }

    /**
     * 给纯图片消息补一句人话，让模型知道"用户发了图但没打字"。
     *
     * <p>不能补成"这张图是什么"这种话 —— 模型会顺着它编。只陈述事实。
     */
    private static String imageOnlyText(String text, List<String> images) {
        boolean placeholderOnly = text == null || text.isBlank() || "[图片]".equals(text.trim());
        if (placeholderOnly && !images.isEmpty()) {
            return "（用户发来 " + images.size() + " 张图片，没有附文字。请看图并说明你看到了什么，"
                    + "如果是需要动手的事，问清楚要做什么。）";
        }
        return text;
    }

    /** 从消息里抽正文。文本直接取；语音用它自带的转文字；媒体给占位描述。 */
    private String extractText(ILinkTypes.WeixinMessage m) {
        if (m.itemList() == null || m.itemList().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (ILinkTypes.MessageItem it : m.itemList()) {
            switch (it.type()) {
                case ILinkTypes.ITEM_TYPE_TEXT -> {
                    if (it.textItem() != null && it.textItem().text() != null) {
                        sb.append(it.textItem().text());
                    }
                }
                case ILinkTypes.ITEM_TYPE_VOICE -> {
                    // 微信自带的语音转文字，能直接用
                    if (it.voiceItem() != null && it.voiceItem().text() != null
                            && !it.voiceItem().text().isBlank()) {
                        sb.append(it.voiceItem().text());
                    } else {
                        sb.append("[语音]");
                    }
                }
                case ILinkTypes.ITEM_TYPE_IMAGE -> sb.append("[图片]");
                case ILinkTypes.ITEM_TYPE_FILE -> {
                    String name = it.fileItem() != null ? it.fileItem().fileName() : null;
                    sb.append(name == null || name.isBlank() ? "[文件]" : "[文件 " + name + "]");
                }
                case ILinkTypes.ITEM_TYPE_VIDEO -> sb.append("[视频]");
                default -> {
                    // 未知类型：不猜，也不静默丢弃
                    log.debug("未处理的消息项类型 {}", it.type());
                }
            }
        }
        return sb.toString();
    }

    private ChannelCredential pickCredential() {
        var list = credentialMapper.selectEnabled();
        if (list.isEmpty()) {
            return null;
        }
        // 目前只支持一个微信号。多账号要按 channel_id 分流，先不做。
        return list.get(0);
    }

    /** iLink 的错误码里哪些代表"凭据失效"。 */
    private static boolean isTokenError(int errcode) {
        // 实测经验：401/403 类语义。保守起见把常见的鉴权类码都算上，
        // 宁可多提示重新登录，也不要拿着废 token 无限重试。
        return errcode == 401 || errcode == 403 || errcode == 40001 || errcode == 40014
                || errcode == 42001;
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 凭据失效。单独一个异常类型，便于外层做"停用 + 提示重登"而不是退避重试。 */
    static class TokenExpiredException extends IOException {
        TokenExpiredException(String message) {
            super(message);
        }
    }
}
