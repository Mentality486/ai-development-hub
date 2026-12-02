package com.aihub.memory.service;

import com.aihub.common.MemoryRecaller;
import org.springframework.stereotype.Component;

/**
 * 给 {@code hub-system} 用的记忆召回实现。
 *
 * <p>适配 {@link MemoryRecaller} 到 {@link MemoryService}：接口只需要"给我一段文本"，
 * 而 service 还有管理侧的一堆方法。分开的好处是 hub-system 拿不到管理能力 ——
 * 提示词拼装不该有删记忆的权限。
 */
@Component
public class MemoryRecallerImpl implements MemoryRecaller {

    private final MemoryService memoryService;

    public MemoryRecallerImpl(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public String recall(String userKey, Long projectId, String agentKey) {
        return memoryService.recall(userKey, projectId, agentKey);
    }

    @Override
    public boolean available() {
        return true;
    }
}
