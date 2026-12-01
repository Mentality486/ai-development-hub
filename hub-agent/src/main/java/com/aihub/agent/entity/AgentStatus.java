package com.aihub.agent.entity;

/** Agent 九状态常量。禁止用布尔值表达可用性——"装了"和"能用"是两件事。 */
public final class AgentStatus {

    /** 可执行文件不存在 */
    public static final String NOT_INSTALLED = "NOT_INSTALLED";
    /** 已安装可执行文件，但缺少 ACP 适配器或无法拉起会话 */
    public static final String INSTALLED = "INSTALLED";
    /** ACP 服务能响应，但未登录/无可用凭据 */
    public static final String UNAUTHENTICATED = "UNAUTHENTICATED";
    /** ACP 握手成功，具备连接能力（尚未验证能否建会话） */
    public static final String CONNECTABLE = "CONNECTABLE";
    /** 握手成功且能建立真实会话，且未达并发上限 */
    public static final String ONLINE = "ONLINE";
    /** 已达最大并发 */
    public static final String BUSY = "BUSY";
    /** 曾在线，心跳超时 */
    public static final String OFFLINE = "OFFLINE";
    /** 探测过程异常（可执行文件存在但跑不起来、握手超时等） */
    public static final String ERROR = "ERROR";
    /** 在线，但不支持当前任务类型 */
    public static final String UNSUPPORTED = "UNSUPPORTED";

    private AgentStatus() {
    }

    /** 该状态是否可被调度器选中执行任务。 */
    public static boolean dispatchable(String status) {
        return ONLINE.equals(status);
    }

    /**
     * 状态的中文说明。
     * 放在实体层而非 Controller，是为了让日志、SSE、报错信息里出现的措辞与界面完全一致，
     * 不会出现"同一个状态在三个地方三种说法"。
     */
    public static String label(String status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case NOT_INSTALLED -> "未安装";
            case INSTALLED -> "已安装";
            case UNAUTHENTICATED -> "未认证";
            case CONNECTABLE -> "可连接";
            case ONLINE -> "在线";
            case BUSY -> "忙碌";
            case OFFLINE -> "离线";
            case ERROR -> "异常";
            case UNSUPPORTED -> "不支持当前任务";
            default -> status;
        };
    }
}
