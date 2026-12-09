package com.aihub.task.mapper;

import com.aihub.task.entity.HubTask;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface HubTaskMapper extends BaseMapper<HubTask> {

    @Select("SELECT * FROM hub_task WHERE task_no = #{taskNo}")
    HubTask selectByNo(@Param("taskNo") String taskNo);

    /**
     * 取一小批排队中的任务，供调度器挑一个"现在真能开跑"的。
     *
     * <p>按 priority 升序再按创建时间升序：优先级相同的按先来后到，
     * 避免低优先级任务被无限插队饿死。
     *
     * <p><b>为什么不能只取一条</b>（实测踩到）：队列顺序是死的（优先级 + 创建时间），而
     * "这条能不能跑"是活的（它指定的 Agent 可能正满载）。原来只取队头一条时，
     * 队头那条如果恰好卡在满载的 Agent 上，调度器会一轮一轮把它领出来、
     * 发现跑不了、再退回去 —— 后面所有任务永远轮不到。这是队头阻塞，
     * 在"一个任务独占一个 Agent"的场景下必然发生。
     *
     * <p>取一批之后由调度器跳过跑不了的那几条，去领能跑的。批大小只影响
     * 一次跳过多少个，不影响正确性（跳过的下轮还会被取到）。
     *
     * <p>老的单条入口 {@code selectNextQueued()} 已经删掉：它还在的时候，
     * 谁想加个"顺手取一条"的地方都会再踩一遍队头阻塞。
     */
    @Select("SELECT * FROM hub_task WHERE status = 'QUEUED' "
            + "ORDER BY priority ASC, created_at ASC LIMIT #{limit}")
    List<HubTask> selectQueuedBatch(@Param("limit") int limit);

    /** 排队中的任务数，用于队列上限判断。 */
    @Select("SELECT COUNT(*) FROM hub_task WHERE status = 'QUEUED'")
    int countQueued();

    @Select("SELECT * FROM hub_task ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectRecent(@Param("limit") int limit);

    @Select("SELECT * FROM hub_task WHERE status = #{status} ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByStatus(@Param("status") String status, @Param("limit") int limit);

    /**
     * 某人能看到的任务。
     *
     * <p><b>为什么必须写成 SQL 而不是"查出来再在 Java 里 filter"</b>：过滤在内存里做，
     * 就必须先把全量读出来，于是 limit 的含义变成"全团队最近 N 条里挑出我的"——
     * 一个刚加入的成员打开任务列表会是空的，而库里明明有他昨天跑的任务。
     * 这是实测发现的：limit=5 时新成员页面上一条任务都没有。
     *
     * <p><b>{@code user_id IS NULL} 的历史任务对所有人可见</b>：那些是账号绑定之前
     * （以及微信侧未绑定白名单）产生的记录。藏起来的话，用户升级后会发现
     * "以前的几十个任务凭空消失了"，而它们其实都在库里。
     */
    @Select("SELECT * FROM hub_task WHERE (user_id = #{userId} OR user_id IS NULL) "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectRecentForUser(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("SELECT * FROM hub_task WHERE status = #{status} "
            + "AND (user_id = #{userId} OR user_id IS NULL) "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByStatusForUser(@Param("status") String status,
                                        @Param("userId") Long userId,
                                        @Param("limit") int limit);

    /**
     * 未绑定系统账号的人能看到的任务：只有 {@code user_id IS NULL} 那些。
     *
     * <p><b>为什么不复用 {@link #selectRecentForUser}</b>：它的条件是
     * {@code user_id = #{userId} OR user_id IS NULL}，传 null 进去会变成
     * {@code user_id = NULL}（SQL 里永不成立），只剩 {@code IS NULL} 那一半 ——
     * 看起来"恰好"是对的，但这是巧合，不是设计。写清楚更好。
     *
     * <p><b>为什么微信查询要走这一条</b>：体检报告 S3 记的是同一个坑的另一面 ——
     * 原来 {@code answerQuery} 调的是 {@code taskService.list(null, 5)}，
     * 也就是"全量最近 5 条"。任何一个白名单用户问一句"任务怎么样"，
     * 看到的都是<b>所有人</b>的任务标题。白名单只解决了"谁能说话"，
     * 没解决"能看见什么"。
     */
    @Select("SELECT * FROM hub_task WHERE user_id IS NULL ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectRecentUnbound(@Param("limit") int limit);

    @Select("SELECT * FROM hub_task WHERE status = #{status} AND user_id IS NULL "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByStatusUnbound(@Param("status") String status,
                                        @Param("limit") int limit);

    /**
     * 插入后按自增主键回填对外编号。
     *
     * <p>与 agent_run 同因：内存计数器重启即归零，必然撞 uk_task_no。
     * 这里先写临时号再回填，保证并发/重启下都不重号。
     */
    @Update("UPDATE hub_task SET task_no = #{taskNo} WHERE id = #{id}")
    int updateTaskNo(@Param("id") Long id, @Param("taskNo") String taskNo);

    /**
     * 状态迁移（带预期旧状态的乐观并发控制）。
     *
     * <p>WHERE 里带 status = #{from} 是关键：两个线程同时想改同一任务时，
     * 只有一个能成功，另一个更新 0 行，可以在业务层立刻发现并放弃，
     * 不会出现"取消后又被执行器改成运行中"这种状态回跳。
     */
    @Update("UPDATE hub_task SET status = #{to}, updated_at = NOW(3), version = version + 1 "
            + "WHERE id = #{id} AND status = #{from}")
    int transition(@Param("id") Long id, @Param("from") String from, @Param("to") String to);

    @Update("UPDATE hub_task SET retry_count = retry_count + 1, updated_at = NOW(3) WHERE id = #{id}")
    int bumpRetry(@Param("id") Long id);

    /**
     * 补上完成时间。
     *
     * <p><b>为什么不能靠 {@code updateById}</b>：那个方法会按主键把整个实体写回去，
     * 而调用点手里这份对象可能已经过期（并发下别人刚改过状态），会把刚写入的
     * {@code status} 覆盖掉。这里只改一列。
     *
     * <p><b>为什么只补不覆盖</b>：{@code finished_at IS NULL} 是条件的一部分。
     * 有些路径（自动重试后再次成功）在一个任务上会多次进入终态，
     * 那时"第一次失败的时间"没有意义，第一次真正完成的时间才有 ——
     * 所以谁先写上就留着谁，后来的不覆盖。
     */
    @Update("UPDATE hub_task SET finished_at = #{at}, updated_at = NOW(3) "
            + "WHERE id = #{id} AND finished_at IS NULL")
    int markFinished(@Param("id") Long id, @Param("at") java.time.LocalDateTime at);

    /**
     * 清空错误信息。
     *
     * <p><b>为什么不能用 {@code updateById} 传 null</b>（踩过两次）：MyBatis-Plus 的
     * {@code updateById} 默认跳过 null 字段（{@code FieldStrategy.NOT_NULL}），
     * 所以 {@code t.setErrorMessage(null); updateById(t);} 实际上什么都没改。
     * 后果是重试成功后 errorMessage 还留着上一轮的错误文字，界面上一个"成功"的任务
     * 挂着"Hub 重启导致执行中断"的红字——比不显示更糟。
     * 需要显式 SQL 才能把列写回 NULL。
     */
    @Update("UPDATE hub_task SET error_message = NULL, updated_at = NOW(3) WHERE id = #{id}")
    int clearError(@Param("id") Long id);

    /**
     * 找出所有"推进中"的任务。
     *
     * <p>这些状态意味着有一个线程正在推进它。Hub 重启后那个线程没了，
     * 但状态还留在库里，任务会永远卡在这里——启动时必须扫出来收尾。
     */
    @Select("SELECT * FROM hub_task WHERE status IN ('ANALYZING','RUNNING','VERIFYING')")
    List<HubTask> selectInFlight();

    /**
     * 记下/清空"正在等哪张审批单"。
     *
     * <p>用显式 SQL 而不是 {@code updateById}：后者跳过 null 值，
     * 于是"把单号清空"这个动作永远写不进库 —— 批复之后任务会一直被当成还在等。
     */
    @Update("UPDATE hub_task SET pending_approval_no = #{no}, updated_at = NOW(3) WHERE id = #{id}")
    int setPendingApproval(@Param("id") Long id, @Param("no") String no);

    /**
     * 所有还在等审批的任务。
     *
     * <p>不看 status 而看单号是否非空：挂起瞬间任务可能还停在 RUNNING（状态迁移
     * 与写单号是两条语句），只看 WAITING_APPROVAL 会漏掉这一小段时间里的任务。
     */
    @Select("SELECT * FROM hub_task WHERE pending_approval_no IS NOT NULL ORDER BY id ASC")
    List<HubTask> selectAwaitingApproval();

    /**
     * 记下上一轮复核否决的原话。
     *
     * <p>显式 SQL 而不是 {@code updateById}：成功时要把它清成 NULL，
     * 而 {@code updateById} 跳过 null 字段 —— 那样"任务已经成功"的行上
     * 会永远挂着上一轮"有问题"的批语，下一次看这个任务的人会一头雾水。
     */
    @Update("UPDATE hub_task SET review_feedback = #{text}, updated_at = NOW(3) WHERE id = #{id}")
    int setReviewFeedback(@Param("id") Long id, @Param("text") String text);

    /**
     * 某个项目在某个时间点之后建过哪些任务（用于重复建单检查）。
     *
     * <p>只取"还活着或已经成功"的：失败和取消的任务不算重复 ——
     * 用户看到失败再派一次是合理的重试，拦下来反而挡住他。
     */
    @Select("SELECT * FROM hub_task WHERE project_id = #{projectId} AND created_at >= #{since} "
            + "AND status NOT IN ('FAILED','CANCELLED') ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectRecentByProject(@Param("projectId") Long projectId,
                                        @Param("since") java.time.LocalDateTime since,
                                        @Param("limit") int limit);

    /**
     * 某个项目最近的任务，<b>不按状态筛</b>。
     *
     * <p><b>为什么不能用上面那条 {@link #selectRecentByProject}</b>：那条排除
     * {@code FAILED/CANCELLED}，是给重复建单检查用的（失败了再派一次是合理的重试，
     * 不该被拦）。但"这个项目最近怎么样"是个<b>汇报</b>问题，用户最想知道的
     * 恰恰是"有没有失败的、为什么失败"。用同一条 SQL 会导致项目页面永远看不到
     * 失败任务 —— 明明刚红过一次，列表里却一片绿。
     */
    @Select("SELECT * FROM hub_task WHERE project_id = #{projectId} ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByProject(@Param("projectId") Long projectId, @Param("limit") int limit);

    /**
     * 某项目里"这个人能看到的"任务。
     *
     * <p>与 {@link #selectRecentForUser} 同一条可见性口径（自己的 + 未绑定账号的历史任务），
     * 只是多了一个项目条件。**不能因为"问的是项目情况"就放成全量**：
     * 体检报告 S3 的教训是白名单只解决"谁能说话"，不解决"能看见什么"。
     */
    @Select("SELECT * FROM hub_task WHERE project_id = #{projectId} "
            + "AND (user_id = #{userId} OR user_id IS NULL) ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByProjectForUser(@Param("projectId") Long projectId,
                                         @Param("userId") Long userId,
                                         @Param("limit") int limit);

    /** 某项目里未绑定系统账号的历史任务（微信侧白名单用户的可见范围）。 */
    @Select("SELECT * FROM hub_task WHERE project_id = #{projectId} AND user_id IS NULL "
            + "ORDER BY id DESC LIMIT #{limit}")
    List<HubTask> selectByProjectUnbound(@Param("projectId") Long projectId, @Param("limit") int limit);

    /** 记下本地提交的 sha（没有提交时为 null）。 */
    @Update("UPDATE hub_task SET commit_sha = #{sha}, updated_at = NOW(3) WHERE id = #{id}")
    int setCommitSha(@Param("id") Long id, @Param("sha") String sha);

    /**
     * 记下合并回默认分支的结果。
     *
     * <p>显式 SQL 而不是 {@code updateById}：合并失败时 {@code mergeSha} 是 null，
     * 而 {@code updateById} 跳过 null 字段 —— 那会把"这次没合成"写成"没动过"，
     * 两种含义完全不同（前者要人处理，后者只是没开开关）。
     */
    @Update("UPDATE hub_task SET merge_status = #{status}, merge_sha = #{sha}, "
            + "merge_note = #{note}, merged_at = #{at}, updated_at = NOW(3) WHERE id = #{id}")
    int setMergeResult(@Param("id") Long id, @Param("status") String status,
                       @Param("sha") String sha, @Param("note") String note,
                       @Param("at") java.time.LocalDateTime at);

    /**
     * 清掉合并结果（重试时用）。
     *
     * <p>不能用 {@code setMergeResult(id, null, ...)} 代替：那样合并失败与
     * "从没合过"会写成同一行数据。重试要的正是后者 —— 上一轮的合并结论
     * 对这一轮的新提交没有任何意义。
     */
    @Update("UPDATE hub_task SET merge_status = NULL, merge_sha = NULL, merge_note = NULL, "
            + "merged_at = NULL, updated_at = NOW(3) WHERE id = #{id}")
    int clearMergeResult(@Param("id") Long id);

    /**
     * 查还有哪些任务占着这个工作区目录（不含自己）。
     *
     * <p><b>为什么必须查</b>：`hub_task.worktree_path` 上没有唯一约束，建任务时的
     * {@code prepareCwd} 对调用方显式传进来的 {@code cwd} 是<b>原样采用、不做任何占用检查</b>。
     * 于是两个（甚至三个）任务可以落在同一个目录里 —— 实测 TASK-10015/10016/10017 就是这样：
     * 三次独立建单都指向 {@code worktrees/TASK-RETRYDEMO}，第一个跑失败的 Agent 留下一个
     * 编译不过的 {@code Broken.java}，之后每个新任务一进门就先编到别人的坏文件，
     * 秒判"编译验收未通过"，而它的需求原文是「只回复 OK 两个字，不要修改任何文件」。
     *
     * <p><b>为什么排除 SUCCESS</b>：成功的任务其改动已经合并回项目分支、工作区在
     * 保留期到了之后会被回收器删掉。它占着目录这件事本身无害（代码就是项目当前的代码），
     * 拿它把用户挡在门外只会让人困惑。真正危险的是"别人还有没处理完的改动"。
     *
     * <p><b>为什么 {@code activeOnly} 要分两种口径</b>：建新任务时，一个失败任务留在
     * 目录里的半成品恰恰是最危险的 —— 它会被算进新任务的 diff，也会让新任务一出门就
     * 编译失败（TASK-10015/16/17 三个失败任务共用 {@code worktrees/TASK-RETRYDEMO}，
     * 每个新的一进来就先编到别人的 {@code Broken.java}），所以建单时连已结束的也算占用。
     * 但<b>重试</b>必须只按"还有没有活着的人在用"来判：重试的本意就是在原来那个目录里
     * 接着干，如果连"另一个早就失败的任务也指着这里"都算占用，那三个都失败的任务会
     * 互相锁死，谁都没法重试 —— 一个用户完全没有出口的死锁，比原来的 bug 更难受。
     */
    @Select("SELECT * FROM hub_task WHERE worktree_path = #{path} "
            + "AND (#{selfId} IS NULL OR id <> #{selfId}) "
            + "AND worktree_cleaned_at IS NULL "
            + "AND status <> 'SUCCESS' "
            + "AND (#{activeOnly} = 0 OR status NOT IN ('FAILED','CANCELLED')) "
            + "ORDER BY id DESC LIMIT 5")
    List<HubTask> selectHoldingWorktree(@Param("path") String path,
                                        @Param("selfId") Long selfId,
                                        @Param("activeOnly") boolean activeOnly);

    /**
     * 记下"这个任务的工作区已经被回收"。
     *
     * <p>显式 SQL 是因为 {@code updateById} 跳过 null，而"回收过了"这个动作
     * 必须写得进去、也必须能被清空（任务重试时工作区会重建）。
     */
    @Update("UPDATE hub_task SET worktree_cleaned_at = #{at}, updated_at = NOW(3) WHERE id = #{id}")
    int setWorktreeCleanedAt(@Param("id") Long id,
                             @Param("at") java.time.LocalDateTime at);

    /**
     * 找出可以回收工作区的任务（终态 + 工作区还没回收 + 有路径 + 已有本地提交）。
     *
     * <p>只挑终态：RUNNING/QUEUED/WAITING_APPROVAL 的任务随时可能继续干活，
     * 把它的工作区删掉等于让下一步在空目录里跑。
     *
     * <p><b>为什么"有本地提交"这条必须写在 SQL 里</b>：它原来是循环体里的一个
     * {@code if}，不满足就 {@code return false}。而候选集是 {@code ORDER BY id ASC
     * LIMIT 5}，于是最老的那 5 个"没有提交"的任务每轮都占满名额、每轮都被跳过，
     * 后面真正可回收的任务永远轮不到 —— 实测 TASK-10115 就这样饿了 40 分钟，
     * 回收器看着像没跑，其实每小时都在跑，只是每次都空转。
     * 判断条件放在取数之前，不可回收的压根不进候选集，就不存在饿死。
     * 交付物表里的 {@code commit_sha} 与 {@code hub_task.commit_sha} 任一非空即可。
     */
    @Select("SELECT t.* FROM hub_task t WHERE t.status IN ('SUCCESS','FAILED','CANCELLED') "
            + "AND t.worktree_path IS NOT NULL AND t.worktree_path <> '' "
            + "AND t.worktree_cleaned_at IS NULL AND t.finished_at IS NOT NULL "
            + "AND t.finished_at < #{before} "
            + "AND t.project_id IS NOT NULL "
            + "AND EXISTS (SELECT 1 FROM hub_project p WHERE p.id = t.project_id "
            + "     AND p.local_path IS NOT NULL AND p.local_path <> '') "
            + "AND t.worktree_path LIKE CONCAT(#{root}, '%') "
            + "AND (t.commit_sha IS NOT NULL AND t.commit_sha <> '' "
            + "  OR EXISTS (SELECT 1 FROM hub_task_delivery d WHERE d.task_id = t.id "
            + "       AND d.commit_sha IS NOT NULL AND d.commit_sha <> '')) "
            + "ORDER BY t.finished_at ASC, t.id ASC LIMIT #{limit}")
    List<HubTask> selectRecyclableWorktrees(@Param("before") java.time.LocalDateTime before,
                                            @Param("root") String root,
                                            @Param("limit") int limit);

    /**
     * 找出"没有本地提交、但工作区可能已经空了"的任务，供回收器第二条腿用。
     *
     * <p><b>为什么需要第二条查询</b>：上面那条查询要求"有 commit_sha"，
     * 而项目关掉自动提交时 {@code commit_sha} 永远是 NULL —— 工作区哪怕干干净净
     * 也永远进不了候选集。实测 8 个工作区全是干净的（{@code git status --porcelain}
     * 零行），其中 5 个就卡在这里，占着几百 MB 一直删不掉。
     *
     * <p><b>为什么不干脆把上面那条查询的 commit 条件去掉</b>：那会重新踩回饥饿的坑。
     * 一个真有未提交改动的任务会永远留在候选集里，它按 {@code finished_at} 排序，
     * 每次都能占满 {@code LIMIT 5}，把后面能删的任务挤掉 —— TASK-10115 就这么饿过 40 分钟。
     *
     * <p>所以两条腿各占各的名额：这条只捞"没有提交"的，脏的会被
     * {@code WorktreeRemover.clean} 挡在删之前，占的也只是这条腿的 5 个位置，
     * 不会影响"有提交"那批正常回收。
     *
     * <p><b>注意这里没法判干净</b>：SQL 判断不了工作区里有没有未提交改动，
     * 那要跑 git。所以这条查询取的是"可能有戏"的超集，真正的判据在 Java 侧。
     *
     * <p><b>两条查询共同的另外三个条件，都是"一定会被拒"的任务，不能进候选集</b>：
     * <ul>
     *   <li>{@code project_id IS NOT NULL} 且项目有 {@code local_path} ——
     *       回收要走 {@code git worktree remove}，它必须知道项目主仓库在哪。
     *       没有项目的主仓库，只能 {@code rm -rf}，而那样会在仓库里留悬空登记。</li>
     *   <li>{@code worktree_path} 以托管根开头 —— 不是我们建的目录一律不碰。</li>
     * </ul>
     *
     * <p>为什么非要写进 SQL：这三条以前是靠 {@code recycleOne} 里 {@code return false}
     * 把关的，结果实测踩了正着 —— 这条腿按 {@code finished_at} 升序取 5 个，
     * 而历史上有 11 个 {@code project_id IS NULL} 的早期任务（目录早就不在了），
     * 它们最老、每轮都占满全部名额、每轮都被拒。真正能删的那 14 个一个都轮不到。
     * 回收器看着在跑，其实永远空转。这就是上面那段注释说的 TASK-10115 饥饿，
     * 换了一条查询又发生了一次。
     *
     * <p>教训写成一句话：<b>凡是"这行一定会被跳过"的条件，都必须写在取数之前</b>。
     */
    @Select("SELECT t.* FROM hub_task t WHERE t.status IN ('SUCCESS','FAILED','CANCELLED') "
            + "AND t.worktree_path IS NOT NULL AND t.worktree_path <> '' "
            + "AND t.worktree_cleaned_at IS NULL AND t.finished_at IS NOT NULL "
            + "AND t.finished_at < #{before} "
            + "AND t.project_id IS NOT NULL "
            + "AND EXISTS (SELECT 1 FROM hub_project p WHERE p.id = t.project_id "
            + "     AND p.local_path IS NOT NULL AND p.local_path <> '') "
            + "AND t.worktree_path LIKE CONCAT(#{root}, '%') "
            + "AND (t.commit_sha IS NULL OR t.commit_sha = '') "
            + "AND NOT EXISTS (SELECT 1 FROM hub_task_delivery d WHERE d.task_id = t.id "
            + "     AND d.commit_sha IS NOT NULL AND d.commit_sha <> '') "
            + "ORDER BY t.finished_at ASC, t.id ASC LIMIT #{limit}")
    List<HubTask> selectRecyclableWorktreesWithoutCommit(@Param("before") java.time.LocalDateTime before,
                                                         @Param("root") String root,
                                                         @Param("limit") int limit);

    /**
     * 把这个账号发起的任务标记为"发起人已删除"。
     *
     * <p><b>为什么不直接删任务</b>：任务是既成事实 —— 它可能改过代码、开过分支、
     * 留过 worktree、写进过审计。抹掉它等于让"谁在什么时候改了什么"无从追查，
     * 而这套系统存在的意义有一半就是留痕。
     *
     * <p><b>为什么不保持原样</b>：{@code selectRecentForUser} 的条件是
     * {@code user_id = 我 OR user_id IS NULL} —— 一个指向已删除账号的任务
     * 两条都不满足，所有人（包括团队长以外的所有人）都看不见它，
     * 它却还在跑或者还在队列里占位。这正是"数据不见了但还在"的另一种形态。
     *
     * <p>改成 NULL 之后它就是"历史遗留任务"，按现有的 NULL 语义对所有人可见。
     * 这是本项目早就定好的兜底方向，不是为删除用户新造的特例。
     */
    @Update("UPDATE hub_task SET user_id = NULL, updated_at = NOW(3) WHERE user_id = #{userId}")
    int detachUser(@Param("userId") Long userId);

    /**
     * 把卡住的任务标记为失败。
     *
     * <p>没有选择"自动重新排队"：重启打断的执行可能已经改了半个文件，
     * 直接重跑会在脏工作区上继续，结果不可预期。交给用户看过报告后点"重试"更安全
     * ——重试只重做未成功的步骤，不会重做已成功的部分。
     */
    @Update("UPDATE hub_task SET status = 'FAILED', error_message = #{reason}, "
            + "finished_at = NOW(3), updated_at = NOW(3), version = version + 1 "
            + "WHERE id = #{id} AND status IN ('ANALYZING','RUNNING','VERIFYING')")
    int markInterrupted(@Param("id") Long id, @Param("reason") String reason);

    /**
     * 只改主执行 Agent，其它列一律不动。
     *
     * <p><b>为什么不能在这里用 {@code updateById}</b>：换将发生在任务刚被判失败之后，
     * 手里的 {@code HubTask} 对象还是失败之前的快照。{@code updateById} 会把整行按内存值
     * 写回（除 null 列），等于用旧状态覆盖掉刚写入的 FAILED —— 任务退回"运行中"，
     * 紧接着的 {@code retry()} 因为"不是失败状态"拒绝执行，自动重试静默失效。
     * 这个坑不是推测：端到端实测踩到过，表现是重试日志已写、任务却停在 FAILED。
     */
    @Update("UPDATE hub_task SET primary_agent_id = #{agentId}, updated_at = NOW(3) WHERE id = #{id}")
    int updatePrimaryAgent(@Param("id") Long id, @Param("agentId") Long agentId);

    /**
     * 按项目统计任务量与成功数，供项目卡片的完成度显示。
     *
     * <p><b>为什么不读 {@code hub_project.task_total / task_success}</b>：那两个冗余列
     * 本来是"建任务时 +1、成功时 +1"维护的，但对应的
     * {@code HubProjectMapper#bumpTaskTotal} 与 {@code #bumpTaskSuccess}
     * 在整仓里<b>一个调用点都没有</b>。实测 project_id=1 底下有 8 个任务（6 个成功），
     * 而 hub_project 那两列一直是 0，页面显示「任务 0/0」，进度条永远空着。
     *
     * <p>冗余计数只有在每个写入点都记得更新时才成立，漏一处就是永久偏差，
     * 而且不会报错、只会让数字变得不可信。这里改成读的时候现算 ——
     * 数据量在"一个团队几百个项目"的量级，聚合查询的成本可以忽略。
     */
    @Select("SELECT project_id AS pid, COUNT(*) AS total, "
            + "SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END) AS ok "
            + "FROM hub_task WHERE project_id IS NOT NULL GROUP BY project_id")
    List<java.util.Map<String, Object>> countByProject();

    /** 各状态计数，供 Dashboard 与任务列表页顶部汇总。 */
    @Select("SELECT status, COUNT(*) AS c FROM hub_task GROUP BY status")
    List<java.util.Map<String, Object>> countByStatus();

    /**
     * 某人可见口径的计数。
     *
     * <p>可见性判据必须和 {@link #selectRecentForUser} 完全一致（
     * {@code user_id = 我 OR user_id IS NULL}），否则会出现"列表里 3 条、
     * 上面写着共 12 条"这种自相矛盾的页面。
     */
    @Select("SELECT status, COUNT(*) AS c FROM hub_task "
            + "WHERE (user_id = #{userId} OR user_id IS NULL) GROUP BY status")
    List<java.util.Map<String, Object>> countByStatusForUser(@Param("userId") Long userId);

    @Select("SELECT status, COUNT(*) AS c FROM hub_task WHERE user_id IS NULL GROUP BY status")
    List<java.util.Map<String, Object>> countByStatusUnbound();

    @Select("SELECT COUNT(*) FROM hub_task WHERE status = 'RUNNING'")
    int countRunning();

    @Select("SELECT COUNT(*) FROM hub_task WHERE status = 'RUNNING' "
            + "AND (user_id = #{userId} OR user_id IS NULL)")
    int countRunningForUser(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM hub_task WHERE status = 'RUNNING' AND user_id IS NULL")
    int countRunningUnbound();

    @Select("SELECT COUNT(*) FROM hub_task WHERE DATE(created_at) = CURDATE()")
    int countToday();

    @Select("SELECT COUNT(*) FROM hub_task WHERE DATE(created_at) = CURDATE() "
            + "AND (user_id = #{userId} OR user_id IS NULL)")
    int countTodayForUser(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM hub_task WHERE DATE(created_at) = CURDATE() AND user_id IS NULL")
    int countTodayUnbound();

    /**
     * 取消前查一眼归属。
     *
     * <p>单独写而不是复用 {@code selectByNo} 再在 Java 里判断：取消是不可逆动作，
     * 判据写在 SQL 里，调用方就没法"先查到再忘记判"。
     */
    @Select("SELECT COUNT(*) FROM hub_task WHERE task_no = #{taskNo} "
            + "AND (user_id = #{userId} OR user_id IS NULL)")
    int countVisibleByNo(@Param("taskNo") String taskNo, @Param("userId") Long userId);
}
