package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 大模型供应商接入点。
 *
 * <p>存的是"怎么连"：地址、模型前缀、以及<b>密钥从哪来</b>。
 * 密钥有两条来源，优先级见 {@link com.aihub.system.llm.ProviderKeys}：
 * <ul>
 *   <li>{@code apiKeyCipher} —— 用户在页面上填的，AES-GCM 密文入库；</li>
 *   <li>{@code apiKeyEnv} —— 部署时写进 deploy/.env 的环境变量名，所有人共用。</li>
 * </ul>
 * 两条都不是明文入库：密文的主密钥在 {@code ~/ai-hub/runtime/master.key}，不在库里。
 *
 * <p>一行可以是<b>团队公用</b>（{@link #ownerUserId} 为 null），也可以是
 * <b>某人私有</b>。私有行的 key 只该由所有者使用 —— 这是"每人用自己的账号"
 * 在数据上的落点。
 */
@Data
@TableName("hub_llm_provider")
public class LlmProvider {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 标识，如 deepseek。 */
    private String providerKey;

    private String displayName;

    /** OpenAI 兼容根地址，不带 /chat/completions。 */
    private String baseUrl;

    /**
     * 存密钥的环境变量名，如 DEEPSEEK_API_KEY。
     *
     * <p>这是"运维通道"：部署时往 deploy/.env 里写一次，所有人共用。
     * 团队形态下每个人要用自己的账号，所以还有 {@link #apiKeyCipher}。
     * 两者的优先级见 {@code ProviderKeys}：页面填的优先，这里兜底。
     */
    private String apiKeyEnv;

    /**
     * 用户在页面上填的密钥，<b>AES-GCM 密文</b>（前缀 {@code v1:}）。
     *
     * <p>主密钥在 {@code ~/ai-hub/runtime/master.key}，不在库里 ——
     * 所以数据库被导走也换不出明文。{@code null} 表示"没在页面上填过"。
     */
    private String apiKeyCipher;

    /** 用的哪个预设（deepseek / zhipu / openrouter / custom …），只用于页面回显与图标。 */
    private String presetKey;

    /**
     * 建这个接入点的人；{@code null} 表示团队公用。
     *
     * <p>与 {@code hub_project.owner_user_id} 同一套语义（V23 定的）：
     * {@code NULL} = 所有人可见；有值 = 只有所有者与团队长能看见、能改、能用。
     *
     * <p><b>为什么不加外键</b>：接入点是配置、账号是账号。账号删了，
     * 这一行该退回"无人认领"由团队长处理，而不是跟着消失 ——
     * 消失会让"这个接入点是谁建的、当初配的什么"彻底无从查起。
     * 清理放在 {@code AccountPurgeService}，那里能和身份表、模型表一起处理。
     */
    private Long ownerUserId;

    /** 模型名前缀。有的渠道要求 deepseek/xxx，直连的 OpenAI 兼容接口不需要。 */
    private String modelPrefix;

    private Integer enabled;

    private Integer sortNo;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
