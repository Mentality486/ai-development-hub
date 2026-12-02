package com.aihub.agent.runtime;

import java.util.List;

/**
 * 过滤 Agent 混进正文里的"启动噪音"。
 *
 * <p><b>为什么需要它</b>：实测 Codex 的 ACP 适配器会把 CLI 的 stderr 告警当成
 * {@code agent_message_chunk} 推过来，于是任务的 output 变成
 * {@code "Model metadata for `workbuddy/deepseek-v4.1-flash` not found. ... PONG"}。
 * 这带来两个实际问题：
 * <ol>
 *   <li>微信/前端看到的"Agent 回答"前面挂着一串英文告警，人得自己找哪句才是答案；</li>
 *   <li>如果后续用 output 做验收判断（例如"输出里是否包含成功标志"），
 *       这些噪音会让判断失真。</li>
 * </ol>
 *
 * <p><b>为什么不是简单丢掉</b>：这些信息在排障时有用（"模型元数据缺失"说明
 * 上下文窗口是猜的），直接丢弃等于掩盖问题。所以过滤掉的内容会以
 * {@code NOTICE} 类型单独留痕，正文干净、日志完整。
 *
 * <p><b>关键教训（踩过一次，比原缺陷更糟）</b>：第一版用"整行正则匹配则丢弃"，
 * 而 Codex 的告警与正文<b>粘在同一行、没有换行</b>（{@code "...cause issues.PONG"}），
 * 整行被判为噪音，<b>PONG 一起被丢了</b> —— 任务显示成功却没有输出。
 * 所以改成"按结束锚点精确切到告警末尾"，锚点之后的内容一律当正文保留。
 *
 * <p><b>为什么只处理开头</b>：这类告警由 CLI 在启动阶段输出，必然排在正文之前。
 * 只在最前面判定，正常内容零延迟透传；一旦判定开头是正文，后面不再过滤，
 * 避免把 Agent 真的在讨论 "Model metadata ... not found" 时误伤。
 */
public final class AgentOutputNoise {

    private AgentOutputNoise() {
    }

    /**
     * 一条噪音识别规则。
     *
     * @param head      告警的起始特征（从文本开头比较，忽略大小写）
     * @param endMarker 告警的结束锚点；找到它就把锚点及其之前的部分全部剥掉。
     *                  为 null 表示"这一整行都是告警"，按换行切。
     */
    private record Rule(String head, String endMarker) {
    }

    /**
     * 已知的启动噪音。用宽松的起始特征 + 明确的结束锚点，而不是整行正则：
     * 告警里会嵌模型名、路径等变量部分，且不同版本措辞会变。
     */
    private static final List<Rule> RULES = List.of(
            // Codex：模型不在它的元数据表里，会用兜底元数据。固定在 "cause issues." 收尾
            new Rule("Model metadata for ", "cause issues."),
            // Codex：非交互模式下读了 stdin
            new Rule("Reading additional input from stdin", "stdin..."),
            // Claude Code：不认识的模型，假设 1M 上下文。这条以换行结尾
            new Rule("Claude Code doesn't recognize the model ", null),
            // 通用：CLI 的常规告警，整行
            new Rule("warning:", null),
            new Rule("WARNING:", null));

    /**
     * 开头缓冲的上限。超过它还没定性，就认定这是正文而不是告警 ——
     * 防止一条永不收尾的"疑似告警"把正文永久扣住。
     */
    private static final int MAX_LEAD_BUFFER = 600;

    /**
     * 从文本开头剥掉噪音前缀，并去掉切剩下的分隔空白（告警与正文之间的换行）。
     *
     * @return 剥掉噪音后的剩余文本；有告警尚未接收完整时返回空串（表示"先全扣住"）
     */
    static String stripLeading(String text) {
        String t = text;
        while (true) {
            // 告警与正文之间通常隔着换行，每轮都先吃掉
            t = stripLeadingWhitespace(t);
            Rule hit = null;
            for (Rule r : RULES) {
                if (startsWithIgnoreCase(t, r.head())) {
                    hit = r;
                    break;
                }
            }
            if (hit == null) {
                return t;
            }
            int cut;
            if (hit.endMarker() == null) {
                // 整行告警：切到行尾（含换行）
                int nl = t.indexOf('\n');
                cut = nl < 0 ? -1 : nl + 1;
            } else {
                // 从 0 开始找锚点，不能从 head 末尾找：有的锚点与起始特征重叠
                // （"Reading additional input from stdin" 的锚点是 "stdin..."，
                //  从 head 末尾往后再也找不到它，会导致这条规则永远不生效）
                int e = t.indexOf(hit.endMarker());
                cut = e < 0 ? -1 : e + hit.endMarker().length();
            }
            if (cut < 0) {
                // 锚点还没到，这条告警还没接收完整
                return "";
            }
            t = t.substring(cut);
        }
    }

    /**
     * 这一段是否"可能是告警的开头"（含尚未收尾的告警、或只是告警的开头片段）。
     *
     * <p>用于流式判断：是 → 继续扣住等后续；不是 → 可以放心当正文吐出去。
     * 没有这一步的话，告警被切成 {@code "Mode"} + {@code "l metadata..."} 两片时，
     * 第一片会因为不匹配任何规则而被当正文提前放行。
     */
    static boolean couldBeNoise(String text) {
        String t = stripLeadingWhitespace(text);
        if (t.isEmpty()) {
            // 纯空白：可能只是还没等到内容
            return true;
        }
        for (Rule r : RULES) {
            // 已匹配到告警但锚点未到
            if (startsWithIgnoreCase(t, r.head())) {
                return true;
            }
            // 还只是告警头的一个前缀片段
            if (startsWithIgnoreCase(r.head(), t)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判定一段文本是否<b>整体</b>都是噪音（不含正文）。
     *
     * <p>用于收尾：{@code finish()} 时若残留全是告警，正文应当是空，而不是把告警当答案。
     */
    static boolean isAllNoise(String text) {
        return stripLeading(text).isBlank();
    }

    private static String stripLeadingWhitespace(String s) {
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i == 0 ? s : s.substring(i);
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.length() >= prefix.length() && s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /**
     * 一次执行期间的开头过滤器。
     *
     * <p>非线程安全，每个 run 一个实例（流式回调是单线程顺序的）。
     */
    public static final class LeadingFilter {

        private final StringBuilder pending = new StringBuilder();
        /** 一旦确认开头是正文，后续全部直通，不再做任何缓冲。 */
        private boolean decided;
        private final StringBuilder noticed = new StringBuilder();

        /**
         * 吃进一段流式文本。
         *
         * @return 可以立即当正文展示的部分；返回空串表示还在缓冲/已判定为噪音
         */
        public String filter(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return "";
            }
            if (decided) {
                return chunk;
            }
            pending.append(chunk);
            String all = pending.toString();

            String stripped = stripLeading(all);
            if (!stripped.isEmpty()) {
                // 剥完还剩东西 → 这就是正文，定案
                decided = true;
                pending.setLength(0);
                noticed.append(all, 0, all.length() - stripped.length());
                return stripped;
            }

            // 剥完是空：要么纯告警/告警未完，要么真的还在开头片段
            if (couldBeNoise(all)) {
                if (all.length() > MAX_LEAD_BUFFER) {
                    // 长得不像告警了，别再扣着，当正文放行
                    decided = true;
                    pending.setLength(0);
                    return all;
                }
                return "";
            }
            // 不是任何告警的形态 → 正文。注意这里用 all 而不是 stripped，
            // 避免把开头的空白吃掉导致正文变形。
            decided = true;
            pending.setLength(0);
            return all;
        }

        /**
         * 结束时把没吐出的残余取回。
         *
         * <p><b>必须调用</b>：流式切片通常不带换行，正文会一直留在缓冲里，
         * 不取出来就变成"任务成功但没有输出"。
         *
         * @return 残余正文
         */
        public String finish() {
            if (decided) {
                String rest = pending.toString();
                pending.setLength(0);
                return rest;
            }
            String all = pending.toString();
            pending.setLength(0);
            if (all.isEmpty()) {
                return "";
            }
            String stripped = stripLeading(all);
            if (stripped.isBlank()) {
                // 全程只有告警，不要把告警当答案
                noticed.append(all);
                return "";
            }
            // 剥掉前缀后剩下的才是正文（这就是 Codex 把告警和答案粘在一行时的情形）
            noticed.append(all, 0, all.length() - stripped.length());
            decided = true;
            return stripped;
        }

        /**
         * 取走被过滤掉的噪音原文，用于以 NOTICE 留存。
         *
         * <p><b>取走即清空</b>：{@code flushMessageBuffer} 在一次 run 里会被调用两次
         * （prompt 返回后一次、finally 里一次），不清空就会落两条一模一样的 NOTICE。
         */
        public String noticedText() {
            String s = noticed.toString().trim();
            noticed.setLength(0);
            return s;
        }
    }
}
