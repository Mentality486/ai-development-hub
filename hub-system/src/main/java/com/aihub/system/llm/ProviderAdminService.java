package com.aihub.system.llm;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.system.entity.LlmProvider;
import com.aihub.system.mapper.LlmProviderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 接入点的"试一试"动作：用一组<b>可能还没入库</b>的配置做真实调用。
 *
 * <p><b>为什么不放进 {@code IdentityService}</b>：那里已经有 6 个构造参数、1200 多行，
 * 而"发一个 HTTP 请求出去"跟"读身份、拼 prompt"是两件不同性质的事。
 * 更实际的原因是 {@code IdentityServicePathTest} 直接 {@code new IdentityService(...)}，
 * 加一个依赖就要改三处测试构造 —— 为了一个测试接口不值得。
 *
 * <p><b>为什么不放在 {@code ModelCatalog} 里</b>：那个只读 {@code /models}，不需要真的推理。
 * 而"列表能拉、推理不能跑"是很常见的状态（额度耗尽、分组未授权），
 * 只用列表判断会给出虚假的通过。所以这里走完整的 {@code /chat/completions}。
 */
@Service
public class ProviderAdminService {

    private static final Logger log = LoggerFactory.getLogger(ProviderAdminService.class);

    private final LlmClient llmClient;
    private final LlmProviderMapper providerMapper;

    public ProviderAdminService(LlmClient llmClient, LlmProviderMapper providerMapper) {
        this.llmClient = llmClient;
        this.providerMapper = providerMapper;
    }

    /**
     * 按标识取供应商，不存在返回 null。
     *
     * <p>给「拉取模型清单」用：它允许只传 {@code provider} 不传 {@code baseUrl}/key，
     * 此时要拿库里的已有配置补齐 —— 「我只想看看这个已有接入点下有哪些模型」
     * 是常见操作，不该逼人再输一遍 key。
     */
    public LlmProvider providerByKey(String provider) {
        if (provider == null || provider.isBlank()) {
            return null;
        }
        return providerMapper.selectByKey(provider.trim());
    }

    /**
     * 测一个接入点能不能用。
     *
     * <p>参数的缺省规则与 {@code discover} 一致：没传的字段从库里已存的供应商补齐，
     * 所以「这个已有接入点还能用吗」不需要用户把 key 再输一遍。
     *
     * @return {@code {ok, model, elapsedMs, reply, error}} —— 失败也返回 200，
     *         让前端统一处理；{@code error} 里是给用户看的原因。
     */
    public Map<String, Object> testConnection(String provider, String baseUrl, String apiKey,
                                              String modelId, String modelPrefix) {
        LlmProvider exist = provider == null || provider.isBlank()
                ? null : providerMapper.selectByKey(provider.trim());

        String base = baseUrl;
        String key = apiKey;
        String prefix = modelPrefix;
        if (exist != null) {
            if (base == null || base.isBlank()) {
                base = exist.getBaseUrl();
            }
            if (prefix == null || prefix.isBlank()) {
                prefix = exist.getModelPrefix();
            }
            if (key == null || key.isBlank()) {
                key = ProviderKeys.resolve(exist).key();
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        try {
            LlmClient.Result r = llmClient.testEndpoint(base, key, modelId, prefix);
            m.put("ok", true);
            m.put("model", r.model());
            m.put("elapsedMs", r.durationMs());
            m.put("reply", r.content() == null ? "" : r.content().trim());
            return m;
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            // 测试失败不是异常事态：用户就是要知道"不通，为什么不通"。
            // 回 200 + error，前端才能把原因显示在那行红字里。
            log.info("接入点 {} 测试未通过：{}", provider, e.getMessage());
            m.put("ok", false);
            m.put("error", e.getMessage());
            return m;
        }
    }

    /**
     * 把一个供应商的密钥从「页面填的」清掉，回落到环境变量。
     *
     * <p>单独一个动作而不是靠 {@code saveProvider} 传空串：清空密钥是有风险的操作
     * （清完就把这个接入点弄坏了），值得一个明确的入口和一句明确的回执。
     */
    public String forgetKey(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商不能为空");
        }
        LlmProvider p = providerMapper.selectByKey(provider.trim());
        if (p == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "未知供应商：" + provider);
        }
        providerMapper.updateKeyCipher(provider.trim(), null);
        ProviderKeys.KeyInfo after = ProviderKeys.resolve(
                providerMapper.selectByKey(provider.trim()));
        if (after.present() && after.source() == ProviderKeys.Source.ENV) {
            return "已清除页面填的 key，现在用的是环境变量 " + after.env();
        }
        return "已清除页面填的 key。这个接入点现在没有可用密钥，切过去会失败。";
    }
}
