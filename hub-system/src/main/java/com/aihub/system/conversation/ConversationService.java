package com.aihub.system.conversation;

import com.aihub.system.llm.LlmClient;
import com.aihub.system.mapper.ConversationMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 对话历史的读写口子。
 *
 * <p><b>为什么单独一层而不是直接在 CommandService 里写 SQL</b>：
 * 历史有两个消费者 —— 对话要"读最近 20 条"，将来对话列表页要"读某段对话的全文"，
 * 两者对"什么算一段对话"的理解必须一致。散在两边迟早分叉。
 *
 * <p><b>为什么每条方法都吞异常返回兜底值</b>：
 * 对话是本系统的主路径，数据库抖动不该让用户"发不出话"。
 * 丢一轮历史是遗憾，发不出去是事故 —— 两者不在一个量级上。
 * 但都要 warn：静默降级会让人以为"小明记性变差了"，而实际是库挂了。
 *
 * <p><b>为什么不用 @Transactional 包住整轮对话</b>：
 * 一次对话要调外部模型（几秒到几十秒），把它放进事务里会一直攥着数据库连接。
 * 这里只让"开对话 + 记两条消息"各自成事务，中间等模型的时间不占连接。
 */
@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    /** 标题截断长度。太长的标题在列表里会被省略号吃掉，反而看不出是哪次对话。 */
    private static final int TITLE_MAX = 60;

    private final ConversationMapper mapper;

    public ConversationService(ConversationMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 取该会话键当前活跃的对话；没有就开一条。
     *
     * <p>并发下两个请求可能同时发现"没有活跃对话"而各自插入 ——
     * {@code uk_conversation_active} 会让第二个插入失败，这里捕获后重查即可，
     * 不需要分布式锁：这是"撞了就重读"能解决的问题，加锁反而要处理锁超时。
     */
    public HubConversation openActive(String sessionKey, Long userId, String channel) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return null;
        }
        try {
            HubConversation c = mapper.selectActive(sessionKey);
            if (c != null) {
                return c;
            }
            HubConversation fresh = new HubConversation();
            fresh.setSessionKey(sessionKey);
            // active_key 是唯一索引的作用对象：ACTIVE 时等于 sessionKey，CLOSED 时置 NULL
            fresh.setActiveKey(sessionKey);
            fresh.setUserId(userId);
            fresh.setChannel(channel == null || channel.isBlank() ? HubConversation.CHANNEL_WEB : channel);
            fresh.setStatus(HubConversation.STATUS_ACTIVE);
            fresh.setMessageCount(0);
            try {
                mapper.insert(fresh);
                return fresh;
            } catch (DuplicateKeyException e) {
                // 另一个请求刚插进去，重读那条即可
                HubConversation existing = mapper.selectActive(sessionKey);
                if (existing != null) {
                    return existing;
                }
                throw e;
            }
        } catch (RuntimeException e) {
            log.warn("打开对话失败（sessionKey={}）：{}", sessionKey, e.getMessage());
            return null;
        }
    }

    /**
     * 读这段对话最近的若干条消息，转成给模型的消息列表。
     *
     * <p>只取 user/assistant 成对的部分：若最近 N 条刚好从 assistant 开始，
     * 开头会有一条孤立的 assistant —— 部分网关会因此 400。
     * 宁可少一轮上下文，也不要整轮对话失败。
     */
    public List<LlmClient.Msg> recentMessages(String sessionKey, int limit) {
        return recentMessages(sessionKey, limit, -1L);
    }

    /**
     * 同上，但排除掉某一条消息。
     *
     * <p><b>这个方法存在的唯一理由，是修一个反复出现的真实 bug</b>：
     * 调用方（{@code CommandService}）的顺序是
     * <pre>
     *   1. appendUser(...)      ← 把用户这句写进库
     *   2. recentMessages(...)  ← 从库里把最近若干条读回来
     *   3. messages.add(user(...)) ← 再把用户这句手工加一次
     * </pre>
     * 于是第 2 步读回来的历史里<b>已经包含第 1 步刚写进去的那句</b>，
     * 第 3 步又加一遍 —— 模型收到两份一模一样的话。
     *
     * <p>为什么只有"缓存冷的时候"才看得见：内存缓存里有这条会话时，
     * {@code historyOf} 走缓存而缓存是在 appendUser <b>之前</b>的快照，
     * 所以不会重复。进程重启、或 LRU 把这会话挤掉之后才回库读，
     * 那一刻就会出现重复。
     *
     * <p>实测证据：库里 user 消息只存了 1 份，模型却回
     * 「你上一句说的是「你好，随便聊一句」，连发了两次，内容一样」，
     * 连测三轮都能复现 —— 而它复现的条件恰好是"每次新建一个会话"，
     * 也就是缓存永远冷的场景。真实用户第一次说话就会撞上。
     *
     * <p>为什么用 id 排除而不是"丢掉最后一条 user"：
     * 并发下另一个线程可能刚追加了一条，丢掉最后一条会丢掉别人的话；
     * 而"刚由我自己写进去的那条"有确定的 id，排除它是精确的。
     *
     * @param excludeMessageId 要排除的消息 id；&lt;= 0 表示不排除
     */
    public List<LlmClient.Msg> recentMessages(String sessionKey, int limit, long excludeMessageId) {
        List<LlmClient.Msg> out = new ArrayList<>();
        if (sessionKey == null || sessionKey.isBlank() || limit <= 0) {
            return out;
        }
        try {
            HubConversation c = mapper.selectActive(sessionKey);
            if (c == null) {
                return out;
            }
            // 多取一条：万一要排除的那条就在这批里，取少了下文会缺一轮
            List<HubConversationMessage> recent =
                    mapper.selectRecentMessages(c.getId(), excludeMessageId > 0 ? limit + 1 : limit);
            // 倒序取出，反转成正序
            for (int i = recent.size() - 1; i >= 0; i--) {
                HubConversationMessage m = recent.get(i);
                if (excludeMessageId > 0 && m.getId() != null && m.getId() == excludeMessageId) {
                    continue;
                }
                out.add(HubConversationMessage.ROLE_USER.equals(m.getRole())
                        ? LlmClient.Msg.user(textOf(m))
                        : LlmClient.Msg.assistant(m.getContent()));
            }
            // 开头不能是 assistant：丢掉直到第一条 user
            while (!out.isEmpty() && !isUserMsg(out.get(0))) {
                out.remove(0);
            }
            // 排除之后可能超出 limit 一条，从头部截掉（保留的是最近的部分）
            while (out.size() > limit) {
                out.remove(0);
            }
        } catch (RuntimeException e) {
            log.warn("读取对话历史失败（sessionKey={}）：{}", sessionKey, e.getMessage());
        }
        return out;
    }

    /**
     * 追加一轮问答。
     *
     * <p>先存 user 再存 assistant：模型调用成功后才有 answer，
     * 但 user 那条必须在调用前就存下来 —— 万一调用中途进程被杀，
     * 至少要留下"用户说过这句话"，否则用户会觉得自己的话被吞了。
     *
     * <p>所以这个方法拆成两步：{@link #appendUser} 在调模型前调，
     * {@link #appendAssistant} 在拿到回复后调。
     */
    public HubConversation appendUser(String sessionKey, Long userId, String channel,
                                      Long projectId, String userText, int imageCount) {
        return appendUserTracked(sessionKey, userId, channel, projectId, userText, imageCount).conversation();
    }

    /**
     * 记下这句话之后一起带回来的括号：对话 + 这条消息的 id。
     *
     * <p><b>为什么要额外返回 messageId</b>：调用方的顺序是"先落库、再读历史、
     * 最后把当前这句拼进去"。落库之后库里就有这句话了，读历史必然把它读回来，
     * 于是同一句话被送给模型两次。唯一的精确解法是知道"刚写进去的那条是哪个 id"，
     * 读历史时把它排除掉 —— 不能靠"丢掉最后一条 user"，
     * 并发下那可能是别人刚追加的另一句话。
     *
     * <p>为什么保留旧签名：{@code appendUser} 有十来个既有调用点与测试，
     * 它们不需要 id。多一个重载比改十个调用点便宜。
     */
    public Appended appendUserTracked(String sessionKey, Long userId, String channel,
                                      Long projectId, String userText, int imageCount) {
        HubConversation c = openActive(sessionKey, userId, channel);
        if (c == null) {
            return new Appended(null, null);
        }
        Long messageId = null;
        try {
            HubConversationMessage m = new HubConversationMessage();
            m.setConversationId(c.getId());
            m.setRole(HubConversationMessage.ROLE_USER);
            m.setContent(userText == null ? "" : userText);
            m.setImageCount(imageCount);
            mapper.insertMessage(m);
            // insertMessage 带 useGeneratedKeys，回填后的 id 就是要排除的那条
            messageId = m.getId();
            mapper.bumpMessage(c.getId());
            if (projectId != null) {
                mapper.bindProjectIfAbsent(c.getId(), projectId);
            }
            // 首条消息拿来当标题。用专门的 UPDATE ... WHERE title IS NULL，
            // 不用 updateById —— 后者会把整对象写回，把刚 +1 的 message_count
            // 覆盖成读出来时的旧值（实测表现为"库里 4 条、计数 3"，永远差一）。
            if (c.getTitle() == null) {
                String title = abbreviate(userText, TITLE_MAX);
                mapper.setTitleIfAbsent(c.getId(), title);
                c.setTitle(title);
            }
        } catch (RuntimeException e) {
            log.warn("写入用户消息失败（sessionKey={}）：{}", sessionKey, e.getMessage());
        }
        return new Appended(c, messageId);
    }

    /**
     * {@link #appendUserTracked} 的返回：这条对话 + 刚写进去的那条消息 id。
     *
     * <p>{@code messageId} 为 null 表示写入失败（已 warn）。此时调用方退回旧行为
     * （不排除任何东西）—— 重复一句话比"写失败还假装成功"轻。
     */
    public record Appended(HubConversation conversation, Long messageId) {
    }

    /** 记住这轮问答的 token 用量：将来算 token 成本时能对到具体某一轮。 */
    public void appendAssistant(HubConversation c, String reply,
                                Integer promptTokens, Integer completionTokens) {
        if (c == null) {
            return;
        }
        try {
            HubConversationMessage m = new HubConversationMessage();
            m.setConversationId(c.getId());
            m.setRole(HubConversationMessage.ROLE_ASSISTANT);
            m.setContent(reply == null ? "" : reply);
            m.setImageCount(0);
            m.setPromptTokens(promptTokens);
            m.setCompletionTokens(completionTokens);
            mapper.insertMessage(m);
            mapper.bumpMessage(c.getId());
        } catch (RuntimeException e) {
            log.warn("写入助手消息失败（conversationId={}）：{}", c.getId(), e.getMessage());
        }
    }

    /**
     * 重新开始：关掉当前活跃对话，历史保留。
     *
     * <p>下一次说话会自动开一条新的 —— 所以这里<b>不需要</b>顺手插一条新对话：
     * 用户点了"重新开始"但接着没说话，库里会多出一条空对话，
     * 在对话列表里显示为一条没有任何内容的记录。
     *
     * @return 被关掉的对话条数
     */
    public int reset(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return 0;
        }
        try {
            return mapper.closeActive(sessionKey);
        } catch (RuntimeException e) {
            log.warn("重置对话失败（sessionKey={}）：{}", sessionKey, e.getMessage());
            return 0;
        }
    }

    /** 当前活跃对话的消息条数，给"这段对话聊了几轮"用。 */
    public int messageCount(String sessionKey) {
        try {
            HubConversation c = mapper.selectActive(sessionKey);
            return c == null || c.getMessageCount() == null ? 0 : c.getMessageCount();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 历史对话（含当前活跃），最近的在前。给未来的对话列表页用。 */
    public List<HubConversation> history(String sessionKey, int limit) {
        try {
            return mapper.selectHistory(sessionKey, Math.min(Math.max(limit, 1), 100));
        } catch (RuntimeException e) {
            log.warn("读取对话列表失败（sessionKey={}）：{}", sessionKey, e.getMessage());
            return List.of();
        }
    }

    /** 某段对话的全部消息。 */
    public List<HubConversationMessage> messagesOf(Long conversationId) {
        try {
            return mapper.selectAllMessages(conversationId);
        } catch (RuntimeException e) {
            log.warn("读取对话消息失败（conversationId={}）：{}", conversationId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 当前活跃对话的最近 N 条消息，正序（早 → 晚）。
     *
     * <p>给页面回读历史用。为什么只读活跃那段：用户点过「重新开始」之后，
     * 上一段已经 CLOSED 了 —— 那是他明确表示"翻篇了"的意思，再把它铺在
     * 界面上等于把按钮变成摆设。
     *
     * <p>没有活跃对话时返回空表（还没开始聊），不是错误。
     */
    public List<HubConversationMessage> messagesOfActive(String sessionKey, int limit) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return List.of();
        }
        try {
            HubConversation c = mapper.selectActive(sessionKey);
            if (c == null) {
                return List.of();
            }
            return mapper.selectLastMessagesAsc(c.getId(), Math.min(Math.max(limit, 1), 200));
        } catch (RuntimeException e) {
            log.warn("读取当前对话消息失败（sessionKey={}）：{}", sessionKey, e.getMessage());
            return List.of();
        }
    }

    /** 带图的那轮，历史里要注明当时有图 —— 否则模型会奇怪"你刚才说的那张图"是哪张。 */
    private static String textOf(HubConversationMessage m) {
        Integer n = m.getImageCount();
        if (n == null || n <= 0) {
            return m.getContent();
        }
        return m.getContent() + "（附 " + n + " 张图片）";
    }

    private static boolean isUserMsg(LlmClient.Msg m) {
        return HubConversationMessage.ROLE_USER.equals(m.role());
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim().replaceAll("\\s+", " ");
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
