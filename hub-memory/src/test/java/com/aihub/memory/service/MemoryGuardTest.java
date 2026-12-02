package com.aihub.memory.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 敏感信息拦截。
 *
 * <p>这层的价值全在"该拒的必须拒、该放的必须放"。两个方向都要测：
 * 漏放一个真密钥 = 凭据被发给第三方模型；误拒一条正常记忆 = 用户反复重试同一段话。
 */
class MemoryGuardTest {

    @Test
    @DisplayName("拒掉 DeepSeek/OpenAI 的 sk- 密钥")
    void rejectsSkKey() {
        var hits = MemoryGuard.scan("部署配置", "模型密钥是 sk-abcdef0123456789abcdef0123456789");
        assertTrue(hits.stream().anyMatch(h -> h.contains("API 密钥")), hits.toString());
    }

    @Test
    @DisplayName("拒掉 GitHub 令牌")
    void rejectsGithubToken() {
        assertTrue(MemoryGuard.scan("git", "用 ghp_1234567890abcdefghijklmnopqrstuvwx 拉代码").size() > 0);
        assertTrue(MemoryGuard.scan("git", "token: github_pat_11ABCDEFG0123456789_abcdefghijklmn").size() > 0);
    }

    @Test
    @DisplayName("拒掉 AWS Access Key")
    void rejectsAwsKey() {
        assertTrue(MemoryGuard.scan("aws", "AKIAIOSFODNN7EXAMPLE 是访问密钥").size() > 0);
    }

    @Test
    @DisplayName("拒掉 JWT")
    void rejectsJwt() {
        String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
                + ".eyJzdWIiOiIxMjM0NTY3ODkwIn0"
                + ".dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
        assertTrue(MemoryGuard.scan("会话", "登录后的 token 是 " + jwt).size() > 0);
    }

    @Test
    @DisplayName("拒掉 PEM 私钥")
    void rejectsPrivateKey() {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow...\n-----END RSA PRIVATE KEY-----";
        assertTrue(MemoryGuard.scan("ssh", pem).size() > 0);
    }

    @Test
    @DisplayName("拒掉 password=真实值 的赋值形态（含数据库连接串）")
    void rejectsPasswordAssignment() {
        assertTrue(MemoryGuard.scan("数据库", "生产库 password=MyS3cretPass!").size() > 0);
        // 运维把连库命令整段贴进记忆是常见操作，这行里的口令必须拦下
        assertTrue(MemoryGuard.scan("数据库", "mysql -p: Hunter2Hunter2 -h 127.0.0.1").size() > 0);
        assertTrue(MemoryGuard.scan("数据库", "mysql --password=Hunter2Hunter2 -h 127.0.0.1").size() > 0);
    }

    @Test
    @DisplayName("中文关键词同样要拦 —— 中文项目里这比英文写得更频繁")
    void rejectsChineseKeywordAssignment() {
        assertTrue(MemoryGuard.scan("x", "密码：Hunter2Hunter2").size() > 0);
        assertTrue(MemoryGuard.scan("x", "生产库口令=Hunter2Hunter2").size() > 0);
        assertTrue(MemoryGuard.scan("x", "中转密钥: sk-abc").size() > 0);
    }

    @Test
    @DisplayName("裸的 -pXXX 不拦 —— -pthread / -parameters 会大量误撞")
    void bareDashPIsNotTreatedAsPassword() {
        // 这条是刻意的取舍：编译参数里 -p 开头的选项很多，误拒会让人不敢用这个功能。
        // 只认 "-p:" 与 "--password=" 这类明确的连接串写法。
        assertTrue(MemoryGuard.scan("构建", "mvn -pthread -parameters 构建失败").isEmpty());
        assertTrue(MemoryGuard.scan("构建", "javac -parameters -Xlint:all").isEmpty());
    }

    @Test
    @DisplayName("正常的工作记忆必须放行 —— 误拒同样有害")
    void allowsNormalMemory() {
        // 这些是真实的记忆形态。它们提到 password/token 但没给值，或给的是占位符。
        String[] normal = {
                "这个项目统一用 JDK 21，Maven 3.9.9",
                "明景 PMS 的根目录没有 pom.xml，实际模块在 pms-server 子目录",
                "所有密钥放 deploy/.env，代码里只读环境变量",
                "password 字段用 bcrypt 存，不要明文",
                "api_key 的取值见 deploy/.env 的 RELAY_API_KEY",
                "token 有效期 30 分钟，过期要重新扫码",
                "这个团队提交信息用中文，格式是 fix: / feat: / docs:",
        };
        for (String s : normal) {
            assertTrue(MemoryGuard.scan("test", s).isEmpty(),
                    "不该拒但拒了：" + s + " → " + MemoryGuard.scan("test", s));
        }
    }

    @Test
    @DisplayName("assertClean 抛出的消息要给出可操作的改法，而不只是「不允许」")
    void errorMessageIsActionable() {
        var ex = assertThrows(com.aihub.common.BusinessException.class,
                () -> MemoryGuard.assertClean("x", "key=sk-abcdef0123456789abcdef0123456789"));
        String msg = ex.getMessage();
        assertTrue(msg.contains("deploy/.env"), "应指引用户去哪放凭据：" + msg);
        assertTrue(msg.contains("系统提示词"), "应解释为什么不能写记忆：" + msg);
    }

    @Test
    @DisplayName("报错里不能回显密钥原文 —— 否则日志又把凭据泄一遍")
    void errorDoesNotEchoSecret() {
        String secret = "sk-abcdef0123456789abcdef0123456789";
        var ex = assertThrows(com.aihub.common.BusinessException.class,
                () -> MemoryGuard.assertClean("x", "key=" + secret));
        assertTrue(!ex.getMessage().contains(secret),
                "报错消息里出现了密钥原文：" + ex.getMessage());
    }

    @Test
    @DisplayName("标题也要扫 —— 有人会图省事把密钥贴标题里")
    void scansTitleToo() {
        assertTrue(!MemoryGuard.scan("sk-abcdef0123456789abcdef0123456789", "无关正文").isEmpty());
    }

    @Test
    @DisplayName("空内容不炸")
    void handlesEmpty() {
        assertDoesNotThrow(() -> MemoryGuard.assertClean(null, null));
        assertEquals(List.of(), MemoryGuard.scan("", ""));
    }

    @Test
    @DisplayName("短串不误判：sk-1 不是密钥")
    void shortPrefixIsNotSecret() {
        assertTrue(MemoryGuard.scan("x", "库名是 sk-test，很短的").isEmpty(),
                "sk-test 长度不足，不该当成密钥");
    }
}
