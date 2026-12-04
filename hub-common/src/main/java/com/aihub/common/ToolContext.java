package com.aihub.common;

/**
 * 当前这一轮对话的上下文：谁在问、问的是哪个项目、挂在哪个会话上。
 *
 * <p><b>为什么需要它</b>：工具接口是 {@code execute(String name, String arguments)} ——
 * 参数完全由模型生成，模型不可能也不该知道"当前用户 id 是多少"。
 * 但 {@code dispatch_agent} 必须知道是谁派的活（决定权限、决定任务归属），
 * {@code web_search} 之类的则完全不需要。所以把"调用方已知的那部分"
 * 从参数里拆出来，放在这里，由实现方按需读取。
 *
 * <p><b>为什么用 ThreadLocal 而不是往 {@link ToolBox#execute} 加参数</b>：
 * 后者要给所有实现类都改签名，而绝大多数工具根本不关心这些值。
 * 更重要的：{@code execute} 的约定是"参数来自模型"，往里混入系统内部状态，
 * 会让人误以为模型也能控制这些字段 —— 那是个权限漏洞的形状。
 *
 * <p><b>只在 {@code CommandService} 里设置与清理</b>：设在这里是因为它是唯一
 * 知道 userId / projectId / sessionKey 三者并且必然在调用线程上的地方。
 * 调用方（微信入站、网页 SSE）不需要知道有这个类存在。
 *
 * <p><b>用完必须 clear</b>：线程池里的线程会被复用，残留的上下文会让下一个用户的
 * 工具调用拿到上一个人的身份 —— 那是最难查的一类 bug。所以
 * {@link CommandService} 用 try/finally 保证清理。
 */
public final class ToolContext {

    private static final ThreadLocal<ToolContext> CURRENT = new ThreadLocal<>();

    private final Long userId;
    private final Long projectId;
    private final String sessionKey;

    private ToolContext(Long userId, Long projectId, String sessionKey) {
        this.userId = userId;
        this.projectId = projectId;
        this.sessionKey = sessionKey;
    }

    public static void set(Long userId, Long projectId, String sessionKey) {
        CURRENT.set(new ToolContext(userId, projectId, sessionKey));
    }

    /** 当前上下文；没有时返回 null（单测、或工具在别的线程被调用）。 */
    public static ToolContext get() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 发起人。null 表示没有登录态（未绑定账号的微信、共享口令）。 */
    public Long userId() {
        return userId;
    }

    /** 这句话所锚定的项目。null 表示没提项目。 */
    public Long projectId() {
        return projectId;
    }

    public String sessionKey() {
        return sessionKey;
    }
}
