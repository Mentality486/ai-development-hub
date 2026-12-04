package com.aihub.task.entity;

/**
 * 任务十态状态机。
 *
 * <p>之所以把状态迁移写成显式表而不是散落在各处的 if：需求里"任务状态"是有明确语义的，
 * 一个任务不可能从 CANCELLED 直接跳回 RUNNING，也不能在 CREATED 就写执行结果。
 * 让非法迁移在代码层直接失败，比事后查库发现脏数据便宜得多。
 *
 * <pre>
 * CREATED ──→ ANALYZING ──→ QUEUED ──→ RUNNING ──→ VERIFYING ──→ SUCCESS
 *    │            │           │          │             │
 *    │            │           │          ├─────────────┴──────→ FAILED
 *    │            │           │          │
 *    │            └──→ WAITING_APPROVAL ─┘
 *    │                     │
 *    └─────────────────────┴──→ CANCELLED（任意执行前状态都可取消）
 *                              PAUSED（执行中可暂停，恢复后回 QUEUED）
 * </pre>
 */
public final class TaskStatus {

    /** 已创建，尚未分析 */
    public static final String CREATED = "CREATED";
    /** 分析中：识别意图、复杂度、任务类型、拆解 */
    public static final String ANALYZING = "ANALYZING";
    /** 等待人工审批（危险操作、生产部署等） */
    public static final String WAITING_APPROVAL = "WAITING_APPROVAL";
    /** 已排队，等待 Agent 空闲 */
    public static final String QUEUED = "QUEUED";
    /** 执行中 */
    public static final String RUNNING = "RUNNING";
    /** 验收中：编译、测试、Diff 检查 */
    public static final String VERIFYING = "VERIFYING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    /** 暂停：可恢复到 QUEUED，不丢进度 */
    public static final String PAUSED = "PAUSED";

    private TaskStatus() {
    }

    /**
     * 是否为终态：终态不允许再迁移，也不允许被队列取走。
     *
     * <p>注意这里把 FAILED 也算终态，但它与 SUCCESS/CANCELLED 不同：
     * FAILED 允许经"重试"回到 QUEUED（见 {@link #canTransition}）。
     * 那为什么还叫终态？因为它的语义是"本次执行已经结束、当前没有线程在推进它"，
     * 队列不该再取它、界面该显示结果而不是进度条。重试是开启新一轮尝试，
     * 不是让本轮继续跑。
     */
    public static boolean terminal(String status) {
        return SUCCESS.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    /**
     * 是否允许通过"重试"重新入队。
     *
     * <p>只有 FAILED。SUCCESS 重试会重做已经验收通过的东西；
     * CANCELLED 是用户主动叫停，重试等于推翻用户意图。这两种要重新做，
     * 应该新建一个任务（这样历史里能看出是两个不同的请求）。
     */
    public static boolean retryable(String status) {
        return FAILED.equals(status);
    }

    /** 是否可被调度引擎取走执行。 */
    public static boolean runnable(String status) {
        return QUEUED.equals(status);
    }

    /** 是否还在"活着"的流程里（用于列表页"进行中"筛选）。 */
    public static boolean active(String status) {
        return !terminal(status);
    }

    /**
     * 状态迁移是否合法。
     *
     * <p>这里刻意写得"宽"：同一状态自迁移允许（重复上报心跳、重复确认），
     * 但不允许跨语义跳跃（例如 CREATED 直接 SUCCESS）。
     */
    public static boolean canTransition(String from, String to) {
        if (from == null || to == null) {
            return false;
        }
        if (from.equals(to)) {
            return true;
        }
        // 重试：FAILED → QUEUED 是唯一允许从终态出去的迁移。
        // 这个例外是实测发现的：最初状态机把 FAILED 当纯终态，于是 retry() 里
        // transition(QUEUED) 必然抛"非法状态迁移：失败 → 排队中"——需求要求的
        // "任务重试"功能实际上从来就不可能成功。允许重试不等于允许状态乱跳，
        // 所以只在 from=FAILED 这一个方向上开这个口子。
        if (FAILED.equals(from)) {
            return QUEUED.equals(to) || CANCELLED.equals(to);
        }
        if (terminal(from)) {
            return false;
        }
        return switch (from) {
            case CREATED -> to.equals(ANALYZING) || to.equals(WAITING_APPROVAL)
                    || to.equals(QUEUED) || to.equals(CANCELLED) || to.equals(FAILED);
            case ANALYZING -> to.equals(WAITING_APPROVAL) || to.equals(QUEUED)
                    || to.equals(FAILED) || to.equals(CANCELLED) || to.equals(PAUSED);
            case WAITING_APPROVAL -> to.equals(QUEUED) || to.equals(CANCELLED)
                    || to.equals(FAILED) || to.equals(PAUSED);
            case QUEUED -> to.equals(RUNNING) || to.equals(CANCELLED)
                    || to.equals(PAUSED) || to.equals(FAILED);
            // RUNNING → WAITING_APPROVAL：Agent 在步骤中途要执行高危动作，被审批门挂起。
            // 这条迁移原本是缺的，于是 WAITING_APPROVAL 在整个系统里没有任何写入方 ——
            // 一个语义上存在的状态，实际从来不会出现，审批中心那 7 张单全是终态。
            case RUNNING -> to.equals(VERIFYING) || to.equals(FAILED)
                    || to.equals(CANCELLED) || to.equals(PAUSED)
                    || to.equals(WAITING_APPROVAL);
            case VERIFYING -> to.equals(SUCCESS) || to.equals(FAILED) || to.equals(CANCELLED);
            case PAUSED -> to.equals(QUEUED) || to.equals(CANCELLED) || to.equals(FAILED);
            default -> false;
        };
    }

    /**
     * 中文标签。
     *
     * <p>与 AgentStatus.label 同理：放实体层，保证日志、SSE、界面措辞一致，
     * 不出现"同一个状态三种说法"。
     */
    public static String label(String status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case CREATED -> "已创建";
            case ANALYZING -> "分析中";
            case WAITING_APPROVAL -> "待审批";
            case QUEUED -> "排队中";
            case RUNNING -> "执行中";
            case VERIFYING -> "验收中";
            case SUCCESS -> "成功";
            case FAILED -> "失败";
            case CANCELLED -> "已取消";
            case PAUSED -> "已暂停";
            default -> status;
        };
    }

    /** 归一化：空值一律当 CREATED，避免库里出现 null 状态。 */
    public static String normalize(String status) {
        return status == null || status.isBlank() ? CREATED : status;
    }
}
