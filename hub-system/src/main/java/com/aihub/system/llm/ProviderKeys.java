package com.aihub.system.llm;

import com.aihub.system.entity.LlmProvider;

/**
 * 一把供应商密钥从哪来：页面填的（加密入库）优先，环境变量兜底。
 *
 * <p><b>为什么是这个顺序</b>：页面填的才是"这个人自己的账号"，环境变量是部署时的运维默认值。
 * 反过来（环境优先）会让页面上填了却没生效，而页面上看不出任何异常 —— 这正是本项目
 * 反复踩过的「改了半天不生效」那类问题。所以顺序固定，并且把结论（{@link #source()}）
 * 一并回给前端展示。
 *
 * <p><b>为什么单独一个类</b>：{@code LlmClient} 要读它、设置页要显示它、将来的用量统计
 * 可能也要读。三处各写一遍「先看库里有没有密文、再 getenv」必然会有一处写反。
 */
public final class ProviderKeys {

    /** 密钥来源，给页面显示用。 */
    public enum Source {
        /** 用户在页面上填的，库里存的是密文。 */
        PAGE("页面填写"),
        /** deploy/.env 注入的环境变量。 */
        ENV("环境变量"),
        /** 两处都没有。 */
        NONE("未配置");

        private final String label;

        Source(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * 解析结果。
     *
     * @param key    明文密钥，可能为 null
     * @param source 来源
     * @param env    {@code Source.ENV} 时是那个环境变量名，便于提示用户去哪找
     */
    public record KeyInfo(String key, Source source, String env) {

        public boolean present() {
            return key != null && !key.isBlank();
        }

        /** 打码后的显示值，没有密钥时返回 null。 */
        public String masked() {
            return KeyCipher.mask(key);
        }
    }

    private ProviderKeys() {
    }

    /** 按「页面 → 环境变量」的顺序取密钥。 */
    public static KeyInfo resolve(LlmProvider p) {
        if (p == null) {
            return new KeyInfo(null, Source.NONE, null);
        }
        String fromPage = KeyCipher.decrypt(p.getApiKeyCipher());
        if (fromPage != null && !fromPage.isBlank()) {
            return new KeyInfo(fromPage, Source.PAGE, null);
        }
        String envName = p.getApiKeyEnv();
        if (envName != null && !envName.isBlank()) {
            try {
                String v = System.getenv(envName);
                if (v != null && !v.isBlank()) {
                    return new KeyInfo(v, Source.ENV, envName);
                }
            } catch (SecurityException e) {
                // 安全管理器拦了 getenv，按"没有"处理，后面会给出明确提示
            }
        }
        return new KeyInfo(null, Source.NONE, envName);
    }

    /**
     * 缺密钥时给用户看的话。
     *
     * <p>必须说清两件事：去哪填、以及「我填过了为什么不生效」（可能填在了环境变量那条路上）。
     */
    public static String missingMessage(LlmProvider p) {
        String name = p == null ? "" : p.getDisplayName();
        String env = p == null ? null : p.getApiKeyEnv();
        StringBuilder sb = new StringBuilder();
        sb.append("供应商 ").append(name).append(" 还没有可用的 API Key。");
        sb.append("请到「跟你的 AI 说话 → 管理接入点 → 编辑」里填上它。");
        if (env != null && !env.isBlank()) {
            sb.append("（也可以继续用 deploy/.env 里的 ").append(env).append("：填完用 deploy/start.sh 重启后端）");
        }
        return sb.toString();
    }
}
