package com.aihub.runtime.worktree;

import com.aihub.common.WorktreeRemover;
import org.springframework.stereotype.Component;

/**
 * {@link WorktreeRemover} 的实现：把请求转给 {@link WorktreeService}。
 *
 * <p>单独一个薄壳子而不是让 {@code WorktreeService} 直接实现接口，是因为
 * {@code hub-runtime} 的 {@code WorktreeService} 有自己的公开 API 语义
 * （抛 {@code BusinessException}、带 {@code WorktreeResult} 等），
 * 让它去实现 {@code hub-common} 里的窄接口会把两个模块的契约绑在一起。
 * 这层壳只做一件事：把接口方法转成 service 调用。
 */
@Component
public class WorktreeRemoverImpl implements WorktreeRemover {

    private final WorktreeService worktreeService;

    public WorktreeRemoverImpl(WorktreeService worktreeService) {
        this.worktreeService = worktreeService;
    }

    @Override
    public boolean managed(String worktreePath) {
        return worktreeService.managed(worktreePath);
    }

    @Override
    public WorktreeState state(String worktreePath) {
        String why = worktreeService.dirtyReason(worktreePath);
        return why == null ? WorktreeState.CLEAN : WorktreeState.dirty(why);
    }

    @Override
    public void remove(String projectPath, String taskNo, boolean force) {
        worktreeService.remove(projectPath, taskNo, force);
    }

    @Override
    public MergeResult mergeBack(String projectPath, String taskNo, String targetBranch) {
        WorktreeService.MergeResult r = worktreeService.mergeBack(projectPath, taskNo, targetBranch);
        return new MergeResult(r.merged(), r.message());
    }
}
