package com.aihub.memory.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 长期记忆。对应表 hub_memory。
 *
 * <p>需求里的五层记忆（用户/项目/Agent/任务/系统）用 {@link #scope} 区分而非五张表 ——
 * 五层字段完全一样，拆表会让跨层检索变成五次 UNION，且新增一层就要动表结构。
 *
 * <p><b>为什么 DB 是唯一真源、Markdown 只是镜像</b>：反过来（Markdown 为准）
 * 就得自己实现并发写、索引和事务，等于重造一个数据库。反过来把 DB 当镜像，
 * 又会出现"页面里改了但 AI 没读到"。所以 DB 主写，导出 Markdown 供人 review。
 *
 * <p><b>敏感信息绝不入库</b>：密钥、密码、Token 一律拒绝写入（{@code MemoryGuard}
 * 做这层拦截）。记忆会被拼进系统提示词发给第三方模型，写进去等于把凭据发出去。
 */
@Data
@TableName("hub_memory")
public class Memory {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** USER / PROJECT / AGENT / TASK / SYSTEM */
    private String scope;

    /**
     * 归属键。
     *
     * <p>USER → 用户 id；PROJECT → 项目 id；AGENT → agent_key；TASK → 任务号；
     * SYSTEM → 固定 "global"。空字符串代表"该层通用"（任何项目/任何 Agent 都适用）。
     */
    private String scopeKey;

    private String title;

    private String content;

    /** 逗号分隔的关键词。检索时做 LIKE 匹配，量大了再换倒排。 */
    private String tags;

    /** MANUAL / AGENT / CHANNEL / IMPORT —— 区分人工录入与自动沉淀。 */
    private String source;

    /**
     * 重要度 1-5。
     *
     * <p>拼 prompt 时按它倒序取前 N 条。存在这个字段是因为上下文有硬上限：
     * 记忆条数会一直长，不可能全塞进去，必须让人能标出"哪几条最重要"。
     */
    private Integer importance;

    /** ACTIVE / ARCHIVED。归档而非删除，保留可追溯性。 */
    private String status;

    /** 被注入进 prompt 的次数。用来发现"从没用上"的记忆，提示人清理。 */
    private Integer hitCount;

    private LocalDateTime lastHitAt;

    private String createdBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String SCOPE_USER = "USER";
    public static final String SCOPE_PROJECT = "PROJECT";
    public static final String SCOPE_AGENT = "AGENT";
    public static final String SCOPE_TASK = "TASK";
    public static final String SCOPE_SYSTEM = "SYSTEM";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_AGENT = "AGENT";
    public static final String SOURCE_CHANNEL = "CHANNEL";
    public static final String SOURCE_IMPORT = "IMPORT";

    /**
     * 对话结束后由模型自己提炼出来的。
     *
     * <p>与 {@link #SOURCE_AGENT} 分开是因为两者的<b>可信度不一样</b>：
     * AGENT 是用户明确说了「记住这个」，存的是原话；AUTO 是模型从闲聊里
     * 判断"这句以后可能用得上"，是二手转述，可能理解偏。
     * 混在一起的话，等发现 AI 记错了一堆，按来源一筛分不清哪些是它自己猜的。
     */
    public static final String SOURCE_AUTO = "AUTO";

    /** SYSTEM 层的归属键固定值。 */
    public static final String GLOBAL_KEY = "global";

    public boolean active() {
        return STATUS_ACTIVE.equals(status);
    }
}
