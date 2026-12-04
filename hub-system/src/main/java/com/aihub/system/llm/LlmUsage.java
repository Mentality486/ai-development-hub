package com.aihub.system.llm;

/**
 * 一次大模型调用的用量记录。
 *
 * <p><b>只记客观发生过的事</b>：调了哪个模型、花了多少 token、耗时多久。
 * 不记"余额""剩余额度"这类由供应商说了算的数字 —— 本地算出来的余额一旦
 * 和真实值漂移，用户按它做决策比看不到更糟。
 *
 * <p>{@code promptTokens} 有个额外用途：它就是<b>这一次请求的上下文长度</b>。
 * 想看"这段对话现在占了多少上下文"，取这个会话最近一次调用的 promptTokens 即可，
 * 不需要另外去数消息字数 —— 数出来的和供应商实际算的永远对不上。
 */
public class LlmUsage {

    public static final String SCENE_STREAM = "stream";
    public static final String SCENE_ONESHOT = "oneshot";
    public static final String SCENE_VISION = "vision";
    public static final String SCENE_SELF_TEST = "self_test";
    /**
     * 对话结束后整理记忆的那次调用。
     *
     * <p>单独一个场景是因为它是<b>后台自发的</b>：用户没点任何东西，费用却在涨。
     * 混进 stream/oneshot 里的话，"这个月钱花哪了"这个问题就答不清楚了 ——
     * 用户只会看到对话次数不多但账单偏高。
     */
    public static final String SCENE_REMEMBER = "remember";

    /**
     * 规则判不准时问模型「这句话要干什么」的那次调用。
     *
     * <p>同样单独记：它也是后台自发的，混进 stream/oneshot 会让账单对不上。
     */
    public static final String SCENE_INTENT = "intent";

    private Long id;
    private String provider;
    private String model;
    private String scene;
    private Long userId;
    private Long projectId;
    private String sessionKey;
    /**
     * 归属的对话（{@code hub_conversation.id}）。
     *
     * <p>光有 sessionKey 分不清"哪一段"：同一个会话键下，每点一次「重新开始」
     * 就换一段对话。只按 sessionKey 取"最近一次调用"，会取到上一段已经关掉的对话，
     * 表现为"点了重新开始，上下文占用还停在旧数字上"。
     *
     * <p>自检不属于任何对话，允许为空。
     */
    private Long conversationId;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private Integer cachedTokens;
    private Integer contextWindow;
    private Long durationMs;
    private Integer ok;
    private String error;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getScene() {
        return scene;
    }

    public void setScene(String scene) {
        this.scene = scene;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getSessionKey() {
        return sessionKey;
    }

    public void setSessionKey(String sessionKey) {
        this.sessionKey = sessionKey;
    }

    public Long getConversationId() {
        return conversationId;
    }

    public void setConversationId(Long conversationId) {
        this.conversationId = conversationId;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Integer getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(Integer totalTokens) {
        this.totalTokens = totalTokens;
    }

    public Integer getCachedTokens() {
        return cachedTokens;
    }

    public void setCachedTokens(Integer cachedTokens) {
        this.cachedTokens = cachedTokens;
    }

    public Integer getContextWindow() {
        return contextWindow;
    }

    public void setContextWindow(Integer contextWindow) {
        this.contextWindow = contextWindow;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Long durationMs) {
        this.durationMs = durationMs;
    }

    public Integer getOk() {
        return ok;
    }

    public void setOk(Integer ok) {
        this.ok = ok;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }
}
