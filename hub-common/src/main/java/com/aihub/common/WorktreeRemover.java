package com.aihub.common;

/**
 * 清理任务工作区的能力。
 *
 * <p><b>为什么用接口而不是直接调 {@code WorktreeService}</b>：调度器与回收任务在
 * {@code hub-task} 里，而 git worktree 的实现住在 {@code hub-runtime}；
 * 更麻烦的是 {@code hub-runtime} 反过来依赖 {@code hub-project}、并不依赖 {@code hub-task}。
 * 让任何一边直接引用另一边都会把依赖图连成环，所以只在这里留一个窄接口，
 * 实现由 {@code hub-runtime} 提供，用 {@code ObjectProvider} 拿 ——
 * 拿不到时（单测）回收环节整体跳过，绝不因为清理失败影响任务本身。
 *
 * <p>实现方必须保证：<b>只删托管目录里的东西</b>。{@link #managed(String)} 就是那道边界，
 * 调用方在调 {@link #remove} 之前必须先问它。
 */
public interface WorktreeRemover {

    /** 路径是否位于本系统的托管工作区根目录之下。 */
    boolean managed(String worktreePath);

    /**
     * 用 {@code git worktree remove} 正规清理。
     *
     * <p>不能换成 {@code rm -rf}：worktree 在仓库的 {@code .git/worktrees/} 下有登记，
     * 直接删目录会留下悬空登记，之后 {@code git worktree list} 报错、同名分支也删不掉。
     *
     * @param projectPath 项目主工作副本（用来执行 git 命令）
     * @param taskNo      worktree 的目录名（不是正式任务号，两者不是一回事）
     * @param force       有未跟踪文件（如 target/）时是否强删
     */
    void remove(String projectPath, String taskNo, boolean force);

    /**
     * 把任务分支合并回目标分支。
     *
     * <p>参数里有 {@code targetBranch} 而不是由实现方自己猜：合并目标是<b>项目配置里填的
     * 默认分支</b>，各项目不一样（master / main / v2.x 都见过）。实现方写死任何一条
     * 都会在别的项目上合错地方。
     *
     * @param projectPath  项目主工作副本
     * @param taskNo       worktree 目录名（不是正式任务号）
     * @param targetBranch 项目配置的默认分支
     * @return 合并结果；实现方不做合并时返回 {@link MergeResult#SKIPPED}
     */
    MergeResult mergeBack(String projectPath, String taskNo, String targetBranch);

    /**
     * 合并结果。
     *
     * @param merged  是否真的合进去了
     * @param message 给人看的一句话（成功说合到了哪，失败说为什么）
     */
    record MergeResult(boolean merged, String message) {
        public static MergeResult ok(String message) {
            return new MergeResult(true, message);
        }

        public static MergeResult fail(String message) {
            return new MergeResult(false, message);
        }

        /** 拿不到实现方时的结果：什么都没做，也不假装做了。 */
        public static final MergeResult SKIPPED =
                new MergeResult(false, "当前环境没有 git 实现，未执行合并");
    }

    /** 拿不到实现时的空对象：什么都不做，不做任何删除。 */
    WorktreeRemover NONE = new WorktreeRemover() {
        @Override
        public boolean managed(String worktreePath) {
            return false;
        }

        @Override
        public void remove(String projectPath, String taskNo, boolean force) {
            // 空实现：没有实现方时绝不删除任何东西
        }

        @Override
        public MergeResult mergeBack(String projectPath, String taskNo, String targetBranch) {
            // 空实现：没有实现方时绝不合并
            return MergeResult.SKIPPED;
        }
    };
}
