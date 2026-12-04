package com.aihub.system.llm;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.HubPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * 把用户自己填的 API Key 加密后存进数据库。
 *
 * <p><b>为什么要加密，而不是照旧只存环境变量名</b>：{@code hub_llm_provider} 原来的设计
 * 是「只存怎么连、不存密钥」，密钥全在 {@code deploy/.env} 里由运维注入。单人自用时这是对的，
 * 但团队形态下每个人要用自己的账号：让成员去 WSL 里改 {@code .env} 再重启后端，
 * 等于把「换个模型」变成一次运维操作。所以必须允许在页面上填。
 *
 * <p><b>加密解决的是什么、不解决什么</b>：
 * <ul>
 *   <li>解决的：数据库被 dump、被误传到别处、被 {@code mysqldump} 进备份包 —— 拿到的只是密文。
 *       主密钥不在库里，所以那些密文解不开。这守住了原来那条「即使数据库被导出也拿不到凭据」。</li>
 *   <li>不解决的：能登录这台 WSL 的人。他能读 {@code ~/ai-hub/runtime/master.key}，
 *       也能读 {@code deploy/.env} —— 这两件事本来就是等价的权限。</li>
 * </ul>
 *
 * <p><b>主密钥从哪来</b>：优先环境变量 {@code HUB_SECRET_KEY}（部署时可以注入口令，
 * 这样连文件都不用落盘）；没有就落到 {@code ~/ai-hub/runtime/master.key}，
 * 首次使用自动生成 32 字节随机数、权限 600。放在 {@code runtime/} 而不是仓库目录，
 * 是因为仓库目录可能被 {@code git clean} 或重新 clone 抹掉 —— 那样所有已存的 key 立刻作废，
 * 而报错表现是「解密失败」，很难让人联想到「密钥文件没了」。
 */
public final class KeyCipher {

    private static final Logger log = LoggerFactory.getLogger(KeyCipher.class);

    /** 环境变量形式的部署级密钥（可选覆盖）。 */
    public static final String ENV_SECRET = "HUB_SECRET_KEY";

    /** 密文前缀。带上它才能区分「从没填过」与「填过但格式不认识」。 */
    private static final String PREFIX = "v1:";

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String ALGO = "AES/GCM/NoPadding";

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 懒加载缓存的密钥，避免每次加解密都读一遍文件。 */
    private static volatile SecretKey cached;

    private KeyCipher() {
    }

    /** 加密。传入空串直接返回 null（表示"没设置"），而不是加密空串。 */
    public static String encrypt(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance(ALGO);
            c.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = c.doFinal(plain.trim().getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            // 加密失败不能让用户以为存上了。宁可报错让他重试。
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "保存密钥失败：" + e.getMessage());
        }
    }

    /**
     * 解密。解不开返回 null 而不是抛异常 —— 调用方（{@code ProviderKeys}）会因此回落到
     * 环境变量；如果环境变量也没有，报的是「没配密钥」这个用户能理解的原因。
     * 而「解密失败」这种话对用户没有任何可操作性，只会让人怀疑系统坏了。
     */
    public static String decrypt(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (!stored.startsWith(PREFIX)) {
            log.warn("库里的密钥不是 {} 格式，无法解密（可能是手工写进去的）", PREFIX);
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (raw.length <= IV_BYTES) {
                return null;
            }
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(raw, 0, iv, 0, IV_BYTES);
            byte[] ct = new byte[raw.length - IV_BYTES];
            System.arraycopy(raw, IV_BYTES, ct, 0, ct.length);
            Cipher c = Cipher.getInstance(ALGO);
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("密钥解密失败（主密钥是不是换过？）：{}", e.getClass().getSimpleName());
            return null;
        }
    }

    /** 已经存过密文了吗。 */
    public static boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    /**
     * 打码显示，形如 {@code sk-ab…3f9a}。
     *
     * <p>只说前后几位：够用户确认「这条是不是我以为的那把 key」，
     * 又不足以让旁人抄走。短于一串的（比如中转站的短 token）只留最后 2 位。
     */
    public static String mask(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        String s = plain.trim();
        if (s.length() <= 8) {
            return "…" + s.substring(Math.max(0, s.length() - 2));
        }
        return s.substring(0, Math.min(5, s.length())) + "…" + s.substring(s.length() - 4);
    }

    /** 取（必要时生成）主密钥。 */
    private static SecretKey key() throws IOException {
        SecretKey k = cached;
        if (k != null) {
            return k;
        }
        synchronized (KeyCipher.class) {
            if (cached != null) {
                return cached;
            }
            cached = load();
            return cached;
        }
    }

    private static SecretKey load() throws IOException {
        String fromEnv = System.getenv(ENV_SECRET);
        if (fromEnv != null && !fromEnv.isBlank()) {
            // 口令变密钥：SHA-256 取 32 字节。口令长度不受限，生成的口令也照样能用。
            return new SecretKeySpec(sha256(fromEnv.trim()), "AES");
        }
        Path file = HubPaths.home().resolve("runtime/master.key");
        if (Files.exists(file)) {
            byte[] raw = Files.readAllBytes(file);
            if (raw.length >= 32) {
                byte[] k = new byte[32];
                System.arraycopy(raw, 0, k, 0, 32);
                return new SecretKeySpec(k, "AES");
            }
            log.warn("主密钥文件 {} 太短（{} 字节），重新生成", file, raw.length);
        }
        byte[] fresh = new byte[32];
        RANDOM.nextBytes(fresh);
        Files.createDirectories(file.getParent());
        Files.write(file, fresh);
        restrictPermissions(file);
        log.info("已生成新的主密钥文件：{}（备份或迁移时请一并带走，否则已存的密钥全部失效）", file);
        return new SecretKeySpec(fresh, "AES");
    }

    /** 只有属主可读写。装在不支持 POSIX 权限的文件系统上时只记一笔，不阻断。 */
    private static void restrictPermissions(Path file) {
        try {
            Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("无法设置主密钥文件权限（{}），请自行确认只有属主可读", e.getMessage());
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }
}
