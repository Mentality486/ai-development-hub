package com.aihub.system.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把网关（WeClaw HTTP 模式）传上来的 {@code messages} 数组折成中枢能用的历史。
 *
 * <p><b>为什么需要它</b>：{@code /v1/chat/completions} 原来只取数组里最后一条
 * user 消息，其余全丢。当时的理由是"第三方传来的数组可能非常长，直接拼进去会撑爆上下文"——
 * 理由成立，但结论下错了：中枢自己确实有一份持久化历史（{@code hub_conversation_message}），
 * 所以正常连续对话并不会丢上下文；<b>可一旦中枢这份是空的</b>（用户点了「重新开始」、
 * 换了会话键、或者网关那边保留着中枢从未见过的一段对话），网关手里的历史就是唯一的一份 ——
 * 这时丢掉它等于把用户前面说的话全删了，而模型只会看到一句孤立的话。
 *
 * <p>所以现在的规则是：<b>中枢有历史就用自己的，没有才采用网关的</b>
 * （见 {@code CommandService.pickHistory}）。两份都用会把同一轮对话各送一遍，
 * 模型会看到用户在重复说话 —— 那比少一段上下文更难解释。
 *
 * <p>采用的时候必须裁剪，不能照单全收：
 * <ul>
 *   <li><b>只保留 user / assistant</b>。网关自己的 {@code system} 是它给"通用 agent"
 *       写的提示词，跟小明的身份、职责、项目规则无关；混进来会让模型同时收到两套互相
 *       矛盾的人格设定。{@code tool} 角色更不行 —— 没有配对的 assistant(tool_calls)，
 *       上游会直接 400。</li>
 *   <li><b>去掉末尾那条"当前这句"</b>。网关把用户刚说的话也放在数组最后，而调用方
 *       还会手工拼一次 {@code Msg.user(userText)}，不去掉就是同一句送两遍。
 *       这个坑在 {@code ConversationService.recentMessages} 那边也踩过一次。</li>
 *   <li><b>开头必须是 user</b>。历史以 assistant 开头时，模型会以为自己在接着
 *       自己的半句话往下说。</li>
 *   <li><b>条数和字符都要封顶</b>。条数对齐 {@code CommandService.HISTORY_LIMIT}；
 *       字符封顶是因为"20 条"完全可能等于 200 万字符（一张报错截图转的 base64 就够）。</li>
 * </ul>
 */
public final class GatewayHistory {

    /** 最多采用多少条。与 {@code CommandService.HISTORY_LIMIT} 一致（20 条 ≈ 10 轮）。 */
    public static final int MAX_MESSAGES = 20;

    /**
     * 最多占多少字符。20000 字符大约 5k token —— 比中枢自己那份历史的预算略宽，
     * 因为这是"唯一一份历史"时的弥补，但也到此为止：再长的历史，信噪比已经低到
     * 不如让模型直接问一句。
     */
    public static final int MAX_CHARS = 20_000;

    /** 剩不足这么多字符时不再往里塞半条消息 —— 半条截断的消息比没有更误导。 */
    private static final int MIN_USEFUL_CHARS = 200;

    /**
     * 截断标记。必须留在正文里，不能只是日志里说一句：
     * 模型看到一段从中间开始的文字，会当成完整的上下文往下接；
     * 有了这个标记它才知道"更早的我看不到，必要时该问一句"。
     */
    private static final String TRUNCATED = "（前文太长，已截断；下面是最近的尾部）…";

    private GatewayHistory() {
    }

    /**
     * 折成可送进模型的历史。
     *
     * @param raw             网关传来的 {@code messages} 原样数组
     * @param currentUserText 本轮用户输入（由调用方另外拼进 messages，这里要去重）
     * @return 可直接 {@code messages.addAll(...)} 的列表；没有可用内容时返回空列表
     */
    public static List<LlmClient.Msg> normalize(List<Map<String, Object>> raw, String currentUserText) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<LlmClient.Msg> picked = new ArrayList<>();
        for (Map<String, Object> m : raw) {
            if (m == null) {
                continue;
            }
            String role = textOf(m.get("role"));
            String content = contentOf(m.get("content"));
            if (content == null || content.isBlank()) {
                continue;
            }
            if ("user".equals(role)) {
                picked.add(LlmClient.Msg.user(content));
            } else if ("assistant".equals(role)) {
                picked.add(LlmClient.Msg.assistant(content));
            }
            // system / tool / 其它一律丢弃：理由见类注释
        }
        // 末尾那条就是本轮输入，调用方还会再拼一次
        if (!picked.isEmpty() && currentUserText != null) {
            LlmClient.Msg last = picked.get(picked.size() - 1);
            if ("user".equals(last.role())
                    && currentUserText.strip().equals(last.content().strip())) {
                picked.remove(picked.size() - 1);
            }
        }
        while (!picked.isEmpty() && !"user".equals(picked.get(0).role())) {
            picked.remove(0);
        }
        if (picked.size() > MAX_MESSAGES) {
            picked = new ArrayList<>(picked.subList(picked.size() - MAX_MESSAGES, picked.size()));
        }
        // 从尾部往前装：越近的话越重要，超预算时先丢最早的
        List<LlmClient.Msg> out = new ArrayList<>();
        int used = 0;
        for (int i = picked.size() - 1; i >= 0; i--) {
            LlmClient.Msg m = picked.get(i);
            String c = m.content();
            boolean isUser = "user".equals(m.role());
            int keep = MAX_CHARS - used;
            if (keep <= 0) {
                break;
            }
            if (c.length() > keep) {
                int take = keep;
                if (!isUser) {
                    // 给前面那条 user 留出位置。不留的话，一条超长的 assistant 回复
                    // 会独自吃光预算，紧接着的"开头必须是 user"把它整条丢掉 ——
                    // 结果是这段历史一条不剩，用户会以为小明完全失忆。
                    take = Math.max(1, Math.min(keep, keep - MIN_USEFUL_CHARS));
                }
                c = TRUNCATED + c.substring(c.length() - take);
            }
            out.add(0, "user".equals(m.role()) ? LlmClient.Msg.user(c) : LlmClient.Msg.assistant(c));
            used += c.length();
        }
        while (!out.isEmpty() && !"user".equals(out.get(0).role())) {
            out.remove(0);
        }
        return out;
    }

    /**
     * OpenAI 兼容接口的 {@code content} 有两种形状：字符串，或零件数组
     * （{@code [{"type":"text","text":"..."},{"type":"image_url",...}]}）。
     * 只取文字零件 —— 图片走的是另一条路，而且把 base64 塞进历史会让每轮都重发一遍。
     */
    private static String contentOf(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof String s) {
            return s;
        }
        if (o instanceof List<?> parts) {
            StringBuilder sb = new StringBuilder();
            for (Object p : parts) {
                if (p instanceof Map<?, ?> part) {
                    Object t = part.get("text");
                    if (t != null) {
                        if (sb.length() > 0) {
                            sb.append('\n');
                        }
                        sb.append(t);
                    }
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        }
        return String.valueOf(o);
    }

    private static String textOf(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
