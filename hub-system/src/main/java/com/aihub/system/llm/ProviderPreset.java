package com.aihub.system.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 常见大模型供应商的预设清单。
 *
 * <p><b>为什么要有预设</b>：这些接入点全是 OpenAI 兼容协议，唯一真正的差异是
 * base_url 里的<b>版本段</b>不统一 —— 多数是 {@code /v1}，智谱是 {@code /v4}，
 * 通义千问是 {@code /compatible-mode/v1}。让人凭记忆拼这一个字符串，
 * 拼错的后果是 404，而 404 在页面上看起来就像"这个服务不通"。
 *
 * <p><b>为什么地址写全而不是只存域名</b>：因为调用方拼的是 {@code baseUrl + "/chat/completions"}，
 * 少一段版本号就整个错。宁可在这里写死，也不要让运行时去猜。
 *
 * <p><b>为什么它是硬编码而不是一张表</b>：预设只影响"新建时帮你填好"，改完就存进
 * {@code hub_llm_provider.base_url} 了，此后真相是那一列。为一份「填表助手」建表、
 * 做增删改查界面，收益远小于维护成本。要加一家，改这里一行即可。
 */
public final class ProviderPreset {

    /**
     * 一个预设。
     *
     * @param presetKey    存进 {@code hub_llm_provider.preset_key}
     * @param displayName  给用户看的名字
     * @param baseUrl      OpenAI 兼容根地址（不含 {@code /chat/completions}）
     * @param defaultModel 建议的默认模型 ID，可为 null（有的聚合站没有"默认"这回事）
     * @param note         一句话说明，帮用户判断该选哪个
     */
    public record Preset(String presetKey, String displayName, String baseUrl,
                         String defaultModel, String note) {
    }

    private static final List<Preset> ALL = List.of(
            new Preset("deepseek", "DeepSeek", "https://api.deepseek.com/v1",
                    "deepseek-flash", "官方直连，国内可直连，按量计费"),
            new Preset("zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4",
                    "glm-4.6", "注意版本段是 /v4，不是 /v1"),
            new Preset("moonshot", "月之暗面 Kimi", "https://api.moonshot.cn/v1",
                    "kimi-k2-0905-preview", "长上下文见长"),
            new Preset("qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "qwen3-max", "阿里云百炼的兼容模式入口"),
            new Preset("siliconflow", "硅基流动", "https://api.siliconflow.cn/v1",
                    "deepseek-ai/DeepSeek-V3", "一个 key 用多家开源模型"),
            new Preset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
                    "anthropic/claude-sonnet-4.5", "聚合站，Claude / GPT 都能走"),
            new Preset("openai", "OpenAI 官方", "https://api.openai.com/v1",
                    "gpt-5", "需要能连外网"),
            new Preset("magpie", "magpie 本地网关", "http://127.0.0.1:3425/v1",
                    null, "本机中转，模型名通常带分组前缀"),
            new Preset("custom", "自定义 / 自建中转", "",
                    null, "自建 LiteLLM、OneAPI、公司内网网关等")
    );

    private ProviderPreset() {
    }

    /** 全部预设，按展示顺序。 */
    public static List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Preset p : ALL) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("presetKey", p.presetKey());
            m.put("displayName", p.displayName());
            m.put("baseUrl", p.baseUrl());
            m.put("defaultModel", p.defaultModel());
            m.put("note", p.note());
            out.add(m);
        }
        return out;
    }

    /** 按 key 取预设，未知返回 null（用户可能存了个已经被删掉的 preset_key）。 */
    public static Preset get(String presetKey) {
        if (presetKey == null || presetKey.isBlank()) {
            return null;
        }
        String k = presetKey.trim();
        for (Preset p : ALL) {
            if (p.presetKey().equals(k)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 由 baseUrl 反推是哪个预设 —— 老数据没有 {@code preset_key} 时用来补一个图标，
     * 反推不出来就当自定义，不报错。
     */
    public static String infer(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "custom";
        }
        String b = baseUrl.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        for (Preset p : ALL) {
            if (!p.baseUrl().isEmpty() && p.baseUrl().equalsIgnoreCase(b)) {
                return p.presetKey();
            }
        }
        return "custom";
    }
}
