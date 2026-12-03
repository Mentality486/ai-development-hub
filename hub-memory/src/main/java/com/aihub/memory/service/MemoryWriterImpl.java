package com.aihub.memory.service;

import com.aihub.common.MemoryWriter;
import com.aihub.common.BusinessException;
import com.aihub.memory.entity.Memory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 给 {@code hub-system} / {@code hub-channel} 用的记忆写入实现。
 *
 * <p>与 {@link MemoryRecallerImpl} 对称：那边只给"读一段文本"，这边只给"写一条"，
 * 都不暴露管理侧的方法 —— 判意图的地方不该有删记忆的权限。
 *
 * <p>来源固定标成 {@link Memory#SOURCE_AGENT}：这条记忆是 AI 在对话里替用户存下来的，
 * 不是人手工录的。将来如果发现 AI 记错了一堆，按 source 一筛就能全找出来。
 */
@Component
public class MemoryWriterImpl implements MemoryWriter {

    private static final Logger log = LoggerFactory.getLogger(MemoryWriterImpl.class);

    private final MemoryService memoryService;

    public MemoryWriterImpl(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public String remember(String userKey, String content, String source) {
        if (userKey == null || userKey.isBlank()) {
            // 没有身份就不存：存到空键上会造成一条谁都取不到、也说不清是谁的记忆
            return "取不到你的身份，这条没存。登录后再试一次。";
        }
        String body = content == null ? "" : content.trim();
        if (body.isEmpty()) {
            return "没听出要记什么内容。";
        }
        Memory m = new Memory();
        m.setScope(Memory.SCOPE_USER);
        m.setScopeKey(userKey);
        // 标题取前 40 字：记忆列表按标题扫，正文可能很长
        m.setTitle(body.length() <= 40 ? body : body.substring(0, 40) + "…");
        m.setContent(body);
        m.setSource(source == null || source.isBlank() ? Memory.SOURCE_AGENT : source);
        // 用户亲口交代的事，重要度给高一点：它是偏好/事实，不是随手记的碎片
        m.setImportance(4);
        try {
            memoryService.create(m, "chat");
            return null;
        } catch (BusinessException e) {
            // 最常见的是 MemoryGuard 拦下的敏感信息。原文要透出去 ——
            // 用户需要知道"哪段被拒了、为什么"，否则只会反复重试同一句话。
            log.info("对话中写记忆被拒（userKey={}）：{}", userKey, e.getMessage());
            return e.getMessage();
        } catch (RuntimeException e) {
            log.warn("对话中写记忆失败（userKey={}）：{}", userKey, e.getMessage());
            return "存储失败：" + e.getMessage();
        }
    }
}
