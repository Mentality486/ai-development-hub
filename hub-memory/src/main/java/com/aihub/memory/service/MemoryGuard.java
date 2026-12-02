package com.aihub.memory.service;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 记忆写入前的敏感信息拦截。
 *
 * <p><b>为什么必须有这一层</b>：记忆会被拼进系统提示词发给第三方模型
 * （DeepSeek / magpie）。一旦有人把明文密码写进记忆，等于把凭据发给了外部服务，
 * 而且会长期留在上下文里，比写在代码里更难清除。
 *
 * <p>需求原文："禁止将密钥、密码、Token 等敏感凭据写入普通记忆文件。"
 * 这一条不能靠自觉 —— 界面上有输入框就会有人往里贴密钥。
 *
 * <p><b>设计取舍</b>：宁可误拒也不放过。误拒只是让用户换个说法，
 * 漏过一个 key 则可能是生产事故。但"误拒"也要给出说得清的理由和修正建议，
 * 否则用户只会反复重试同一段文字。
 */
public final class MemoryGuard {

    /**
     * 密钥形态的特征串。
     *
     * <p>顺序无关紧要，命中任意一条就拒。每条都是真实见过的前缀形态：
     * - sk- / sk-proj- ：OpenAI、DeepSeek、magpie 的 API key
     * - ghp_ / github_pat_ ：GitHub token
     * - AKIA ：AWS access key
     * - xoxb- / xoxp- ：Slack token
     * - AIza ：Google API key
     * - 私钥头 ：PEM 文件内容
     */
    /**
     * 口令类字段名。
     *
     * <p>SECRET 与 BENIGN 必须共用同一个定义，否则新增一种写法时容易只改一边 ——
     * 改了 SECRET 忘了 BENIGN，对应的豁免就失效了。
     *
     * <p><b>为什么 \b 只加在英文分支上</b>：Java 正则的 \b 是"单词字符边界"，
     * 而中文默认不算单词字符。写成 {@code \b(密码|口令)} 时，前面的汉字和"密"之间
     * 没有边界，整条规则永远不命中 —— 看起来加了防护，实际一次都没生效过。
     * 英文用 {@code (?<!A-Za-z)} 防止 "mypassword=" 这类前缀误判。
     *
     * <p>必须声明在 SECRET_PATTERNS 之前：静态字段按文本顺序初始化，
     * 提前引用会编译不过（illegal forward reference）。
     */
    private static final String KEYWORD =
            "(?:(?<![A-Za-z])(?:password|passwd|pwd|secret|token|api[_-]?key)|密码|口令|密钥|令牌)";

    private static final Pattern[] SECRET_PATTERNS = {
            // 各类 API key 前缀 + 足够长的随机串。长度门槛避免把 "sk-1" 这种误判。
            Pattern.compile("\\bsk-[A-Za-z0-9_\\-]{16,}"),
            Pattern.compile("\\bsk-proj-[A-Za-z0-9_\\-]{16,}"),
            Pattern.compile("\\bghp_[A-Za-z0-9]{20,}"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}"),
            Pattern.compile("\\bgho_[A-Za-z0-9]{20,}"),
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            Pattern.compile("\\bxox[baprs]-[A-Za-z0-9\\-]{10,}"),
            Pattern.compile("\\bAIza[0-9A-Za-z_\\-]{30,}"),
            // JWT：三段 base64url，第一段固定以 eyJ 开头（{" 的 base64）
            Pattern.compile("\\beyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}"),
            // PEM 私钥
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
            // 形如 password=xxx / token: xxx / 密码：xxx 的赋值，值有足够长度才算。
            // 中文关键词（密码/口令/密钥/令牌）在中文项目里比英文更常见，漏了这半边等于没防。
            Pattern.compile("(?i)" + KEYWORD + "\\s*[=:：]\\s*\\S{6,}"),
            // 数据库连接串里的密码。这是最容易被整段贴进记忆的形态。
            // 只认显式的 "-p:" 与 "--password="，**不认裸的 "-pXXX"** ——
            // "-pthread"、"-parameters" 这类编译参数会大量误撞，误拒的代价一样是让人不敢用这功能。
            Pattern.compile("(?i)(--password\\s*[=:]|-p[:-])\\s*\\S{6,}"),
    };

    /**
     * 明显是在"描述字段"而非"给值"的写法。
     *
     * <p>没有这层豁免，「密码字段用 bcrypt 存」这种正常记忆会被误拒 ——
     * 它命中了 password 模式但后面跟的不是真值。豁免条件是：等号后是常见的
     * 占位词或说明性中文。
     */
    private static final Pattern BENIGN =
            Pattern.compile("(?i)^" + KEYWORD + "\\s*[=:：]\\s*" +
                    "(<[^>]*>|\\*+|x{3,}|待填|见\\s*env|见配置|见\\s*deploy|环境变量|可选|必填|字段|参数|$|无|null|空)");

    private MemoryGuard() {
    }

    /**
     * 校验内容是否可写入记忆。
     *
     * @param title   标题
     * @param content 正文
     * @throws BusinessException 命中敏感信息时抛出，消息里说明怎么改
     */
    public static void assertClean(String title, String content) {
        List<String> hits = scan(title, content);
        if (!hits.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这段内容里有疑似密钥/口令，不能写进记忆：" + String.join("、", hits)
                            + "。记忆会被拼进系统提示词发给外部模型，写进去等于把凭据发出去。"
                            + "凭据请放 deploy/.env 并在记忆里只写「见 deploy/.env 的 XXX」这个变量名。");
        }
    }

    /**
     * 扫描并返回命中的类型描述（用于报错与审计日志）。
     *
     * <p>返回描述而非原文 —— 报错信息本身也会进日志，把密钥回显一遍等于又泄露一次。
     */
    public static List<String> scan(String title, String content) {
        List<String> hits = new ArrayList<>();
        String text = (title == null ? "" : title) + "\n" + (content == null ? "" : content);

        for (Pattern p : SECRET_PATTERNS) {
            var m = p.matcher(text);
            if (!m.find()) {
                continue;
            }
            String matched = m.group();
            // 赋值形态要过豁免检查
            if (BENIGN.matcher(matched).find()) {
                continue;
            }
            hits.add(describe(p));
        }
        return hits;
    }

    /** 只返回类型名，不回显原文。 */
    private static String describe(Pattern p) {
        String s = p.pattern();
        if (s.contains("sk-proj")) {
            return "OpenAI/DeepSeek 项目密钥（sk-proj-…）";
        }
        if (s.contains("sk-")) {
            return "API 密钥（sk-…）";
        }
        if (s.contains("github_pat")) {
            return "GitHub 细粒度令牌（github_pat_…）";
        }
        if (s.contains("ghp_") || s.contains("gho_")) {
            return "GitHub 令牌（gh*_…）";
        }
        if (s.contains("AKIA")) {
            return "AWS Access Key（AKIA…）";
        }
        if (s.contains("xox")) {
            return "Slack 令牌（xox*-…）";
        }
        if (s.contains("AIza")) {
            return "Google API Key（AIza…）";
        }
        if (s.contains("eyJ")) {
            return "JWT 令牌（eyJ…）";
        }
        if (s.contains("PRIVATE KEY")) {
            return "私钥文件内容";
        }
        if (s.contains("--password")) {
            return "数据库连接口令（-p: / --password= 后跟真实值）";
        }
        return "疑似口令赋值（password=/密码： 后跟真实值）";
    }
}
