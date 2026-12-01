package com.aihub.task.entity;

/**
 * 任务类型与复杂度常量。
 *
 * <p>这两个维度共同决定"谁来干"：类型决定需要什么能力码（映射见 {@link #capabilityOf}），
 * 复杂度决定要不要拆步骤、要不要复核。把它们放在一起是有意的——调度器如果只按
 * "谁在线"选人，那和轮询没区别；必须先从需求里读出类型。
 */
public final class TaskType {

    public static final String CODE_CHANGE = "CODE_CHANGE";
    public static final String BUG_FIX = "BUG_FIX";
    public static final String CODE_REVIEW = "CODE_REVIEW";
    public static final String TESTING = "TESTING";
    public static final String ANALYSIS = "ANALYSIS";
    public static final String DOCUMENT = "DOCUMENT";
    public static final String OTHER = "OTHER";

    /** 复杂度 */
    public static final String SIMPLE = "SIMPLE";
    public static final String MEDIUM = "MEDIUM";
    public static final String COMPLEX = "COMPLEX";

    private TaskType() {
    }

    /**
     * 任务类型 → 能力码。
     *
     * <p>能力码必须与 agent_capability.capability_code 的取值完全一致，
     * 否则匹配分会全部落空、退化成"谁在线选谁"。
     */
    public static String capabilityOf(String taskType) {
        if (taskType == null) {
            return "AUX_DEV";
        }
        return switch (taskType) {
            case CODE_CHANGE -> "JAVA_DEV";
            case BUG_FIX -> "BUGFIX";
            case CODE_REVIEW -> "CODE_REVIEW";
            case TESTING -> "TESTING";
            case ANALYSIS -> "ARCH_ANALYSIS";
            case DOCUMENT -> "AUX_DEV";
            default -> "AUX_DEV";
        };
    }

    public static String label(String taskType) {
        if (taskType == null) {
            return "其他";
        }
        return switch (taskType) {
            case CODE_CHANGE -> "代码开发";
            case BUG_FIX -> "缺陷修复";
            case CODE_REVIEW -> "代码审查";
            case TESTING -> "测试";
            case ANALYSIS -> "分析";
            case DOCUMENT -> "文档";
            default -> "其他";
        };
    }

    public static String complexityLabel(String complexity) {
        if (complexity == null) {
            return "简单";
        }
        return switch (complexity) {
            case MEDIUM -> "中等";
            case COMPLEX -> "复杂";
            default -> "简单";
        };
    }

    /**
     * 从自然语言需求里推断任务类型。
     *
     * <p>这是关键词兜底，不是"AI 理解"：第一阶段没有接入总指挥 LLM 的意图识别时，
     * 用可解释的关键词规则比假装有智能更诚实——至少每条调度决策都能说清依据。
     * 未来接入 LLM 后，这层保留为"LLM 不可用时的降级路径"。
     */
    public static String infer(String requirement) {
        if (requirement == null || requirement.isBlank()) {
            return OTHER;
        }
        String r = requirement.toLowerCase();
        if (containsAny(r, "修复", "bug", "报错", "异常", "不工作", "失败", "fix")) {
            return BUG_FIX;
        }
        if (containsAny(r, "审查", "review", "检查代码", "代码质量")) {
            return CODE_REVIEW;
        }
        if (containsAny(r, "测试", "单测", "test", "junit", "覆盖率")) {
            return TESTING;
        }
        if (containsAny(r, "分析", "调研", "评估", "为什么", "架构", "梳理")) {
            return ANALYSIS;
        }
        if (containsAny(r, "文档", "readme", "注释", "说明")) {
            return DOCUMENT;
        }
        if (containsAny(r, "新增", "添加", "增加", "加上", "补充", "实现", "开发", "写一个", "编写",
                "改造", "重构", "add", "implement", "create", "refactor")) {
            return CODE_CHANGE;
        }
        return OTHER;
    }

    /**
     * 从需求推断复杂度。
     *
     * <p>判据是"要不要拆步骤"：单一文件小改动算简单；涉及构建测试、或多个动作算中等；
     * 明确的多阶段（先分析再改再测）或多个模块算复杂。
     */
    public static String inferComplexity(String requirement) {
        if (requirement == null || requirement.isBlank()) {
            return SIMPLE;
        }
        String r = requirement.toLowerCase();
        int hits = 0;
        for (String kw : new String[]{"并且", "然后", "之后", "同时", "还要", "再", "以及", "分别",
                "and then", "also", "after that"}) {
            if (r.contains(kw)) {
                hits++;
            }
        }
        boolean multiStage = hits >= 1;
        boolean heavy = containsAny(r, "重构", "refactor", "架构", "全部", "所有", "模块",
                "整个项目", "多个文件", "迁移");
        if (heavy || hits >= 2) {
            return COMPLEX;
        }
        if (multiStage || containsAny(r, "测试", "编译", "build", "test", "验证")) {
            return MEDIUM;
        }
        return SIMPLE;
    }

    private static boolean containsAny(String text, String... keys) {
        for (String k : keys) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }
}
