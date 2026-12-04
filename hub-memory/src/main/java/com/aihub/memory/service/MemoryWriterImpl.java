package com.aihub.memory.service;

import com.aihub.common.MemoryScope;
import com.aihub.common.MemoryWriter;
import com.aihub.common.BusinessException;
import com.aihub.memory.entity.Memory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 给 {@code hub-system} / {@code hub-channel} / {@code hub-task} 用的记忆写入实现。
 *
 * <p>与 {@link MemoryRecallerImpl} 对称：那边只给"读一段文本"，这边只给"写一条"，
 * 都不暴露管理侧的方法 —— 判意图的地方不该有删记忆的权限。
 *
 * <p>来源固定标成 {@link Memory#SOURCE_AGENT}：这条记忆是 AI 在对话里替用户存下来的，
 * 不是人手工录的。将来如果发现 AI 记错了一堆，按 source 一筛就能全找出来。
 *
 * <p><b>关于五层：</b>这个类原来只会写用户层 —— 五层记忆里另外四层（项目、Agent、任务、
 * 系统）在读取路径上一直是有代码的，但<b>没有任何写入方</b>，于是库里恒为 0 条，
 * 那三层等于从没生效过。现在按 {@link MemoryScope} 分派，谁有真实内容谁就能写自己的层。
 */
@Component
public class MemoryWriterImpl implements MemoryWriter {

    private static final Logger log = LoggerFactory.getLogger(MemoryWriterImpl.class);

    /** 用户亲口交代的重要度：它是偏好/事实，不是随手记的碎片。 */
    private static final int IMPORTANCE_SAID = 4;

    /** 系统自动沉淀的重要度，比人说的低一档（理由见 {@link #rememberAuto}）。 */
    private static final int IMPORTANCE_AUTO = 3;

    /** 标题取前 40 字：记忆列表按标题扫，正文可能很长。 */
    private static final int TITLE_MAX = 40;

    private final MemoryService memoryService;

    public MemoryWriterImpl(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public String remember(String userKey, String content, String source) {
        return write(MemoryScope.USER, userKey, content,
                blank(source) ? Memory.SOURCE_AGENT : source, IMPORTANCE_SAID, "chat", false);
    }

    /**
     * 自动沉淀：对话结束后模型挑出来的那条。
     *
     * <p><b>重要度给 3，比用户亲口交代的 4 低一档</b>。理由：记忆召回是按
     * {@code importance DESC, updated_at DESC} 排序的，而每层只取
     * {@code memory.recall.per-scope} 条（默认 8）。自动沉淀会随着使用慢慢变多，
     * 如果和用户明说的话同级，迟早会把「请你记住」的那几条挤出召回窗口 ——
     * 表现就是"我明明让它记住过，它又说不知道"。低一档保证人说的永远排在前面。
     *
     * <p>标题取前 40 字与手动那条一致：列表页按标题扫。
     */
    @Override
    public boolean rememberAuto(String userKey, String content) {
        return write(MemoryScope.USER, userKey, content,
                Memory.SOURCE_AUTO, IMPORTANCE_AUTO, "auto", true) == null;
    }

    /**
     * 按层写入（S10）。
     *
     * <p>为什么要有这个方法：任务跑完之后"这个任务怎么做的、改了哪些文件"属于<b>任务记忆</b>，
     * 某个 Agent 在某类活上的经验属于<b>Agent 记忆</b>。它们都不是"用户的偏好"，
     * 塞进用户层会让用户自己的偏好被任务流水挤掉，而且换个用户就看不出区别了。
     */
    @Override
    public String rememberIn(String scope, String scopeKey, String content, String source) {
        return write(scope, scopeKey, content,
                blank(source) ? Memory.SOURCE_AGENT : source, IMPORTANCE_SAID, "chat", false);
    }

    @Override
    public boolean rememberAutoIn(String scope, String scopeKey, String content) {
        return write(scope, scopeKey, content,
                Memory.SOURCE_AUTO, IMPORTANCE_AUTO, "auto", true) == null;
    }

    /**
     * 固定标题覆盖写（S10）。
     *
     * <p>系统自己产出的记忆走这条：任务复盘、Agent 战绩、项目最近交付、中枢运行概况。
     * 每种摘要每层每键恒为一条，内容是"最近一次"而不是流水账 ——
     * 理由见 {@link MemoryWriter#rememberTitled}。
     */
    @Override
    public String rememberTitled(String scope, String scopeKey, String title, String content,
                                 String source) {
        String layer = MemoryScope.normalize(scope);
        if (layer == null) {
            return "「" + scope + "」不是有效的记忆层级。";
        }
        if (title == null || title.isBlank()) {
            return write(layer, scopeKey, content, source, IMPORTANCE_AUTO, "auto", true);
        }

        String key;
        if (MemoryScope.SYSTEM.equals(layer)) {
            key = MemoryScope.GLOBAL_KEY;
        } else {
            key = scopeKey == null ? "" : scopeKey.trim();
            if (key.isEmpty()) {
                return "写「" + MemoryScope.label(layer) + "」层记忆要给归属键，这条没存。";
            }
        }

        String body = content == null ? "" : content.trim();
        if (body.isEmpty()) {
            return "没听出要记什么内容。";
        }

        Memory m = new Memory();
        m.setScope(layer);
        m.setScopeKey(key);
        m.setTitle(title);
        m.setContent(body);
        m.setSource(blank(source) ? Memory.SOURCE_AUTO : source);
        m.setImportance(IMPORTANCE_AUTO);
        try {
            memoryService.upsertByTitle(m, "auto");
            return null;
        } catch (BusinessException e) {
            log.debug("写{}层记忆被拒（{}）：{}", layer, key, e.getMessage());
            return e.getMessage();
        } catch (RuntimeException e) {
            log.debug("写{}层记忆失败（{}）：{}", layer, key, e.getMessage());
            return "存储失败：" + e.getMessage();
        }
    }

    /**
     * 所有写入都收在这里：五条入口的区别只有"层 / 重要度 / 来源 / 打不打日志"。
     *
     * @return null 表示写成功；非 null 是给人看的失败原因（自动写入那条会把它丢掉）
     */
    private String write(String scope, String scopeKey, String content, String source,
                         int importance, String operator, boolean quiet) {
        String layer = MemoryScope.normalize(scope);
        if (layer == null) {
            return "「" + scope + "」不是有效的记忆层级。";
        }

        String key;
        if (MemoryScope.SYSTEM.equals(layer)) {
            // 系统层只有一份，归属键固定 global。调用方传什么都不该造出第二份 ——
            // MemoryService.validate 会因为非 global 而抛错，这里先扶正，避免写不进去。
            key = MemoryScope.GLOBAL_KEY;
        } else {
            key = scopeKey == null ? "" : scopeKey.trim();
            if (key.isEmpty()) {
                // 用户层留空会被"通用记忆"召回注入到所有人，另外三层留空则谁都取不到
                if (MemoryScope.USER.equals(layer)) {
                    return "取不到你的身份，这条没存。登录后再试一次。";
                }
                return "写「" + MemoryScope.label(layer) + "」层记忆要给归属键，这条没存。";
            }
        }

        String body = content == null ? "" : content.trim();
        if (body.isEmpty()) {
            return "没听出要记什么内容。";
        }

        Memory m = new Memory();
        m.setScope(layer);
        m.setScopeKey(key);
        m.setTitle(body.length() <= TITLE_MAX ? body : body.substring(0, TITLE_MAX) + "…");
        m.setContent(body);
        m.setSource(source);
        m.setImportance(importance);
        try {
            memoryService.create(m, operator);
            return null;
        } catch (BusinessException e) {
            // 最常见的是 MemoryGuard 拦下的敏感信息。原文要透出去 ——
            // 用户需要知道"哪段被拒了、为什么"，否则只会反复重试同一句话。
            if (quiet) {
                log.debug("自动写记忆被拒（{}层 {}）：{}", layer, key, e.getMessage());
            } else {
                log.info("写入记忆被拒（{}层 {}）：{}", layer, key, e.getMessage());
            }
            return e.getMessage();
        } catch (RuntimeException e) {
            // 不往用户面前抛：自动写入不是他要的动作。最常见的是 MemoryGuard 拦下密钥，
            // 那条本来就不该存。
            if (quiet) {
                log.debug("自动写记忆失败（{}层 {}）：{}", layer, key, e.getMessage());
                return "存储失败：" + e.getMessage();
            }
            log.warn("写入记忆失败（{}层 {}）：{}", layer, key, e.getMessage());
            return "存储失败：" + e.getMessage();
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
