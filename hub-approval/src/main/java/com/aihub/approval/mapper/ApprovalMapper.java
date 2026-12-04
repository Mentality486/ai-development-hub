package com.aihub.approval.mapper;

import com.aihub.approval.entity.Approval;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface ApprovalMapper extends BaseMapper<Approval> {

    @Select("SELECT * FROM hub_approval WHERE approval_no = #{no}")
    Approval selectByNo(@Param("no") String approvalNo);

    @Select("SELECT * FROM hub_approval WHERE status = 'PENDING' ORDER BY created_at DESC")
    List<Approval> selectPending();

    @Select("SELECT * FROM hub_approval ORDER BY id DESC LIMIT #{limit}")
    List<Approval> selectRecent(@Param("limit") int limit);

    @Select("SELECT * FROM hub_approval WHERE task_id = #{taskId} ORDER BY id")
    List<Approval> selectByTask(@Param("taskId") Long taskId);

    @Select("SELECT * FROM hub_approval WHERE dedup_key = #{key}")
    Approval selectByDedupKey(@Param("key") String dedupKey);

    @Select("SELECT COUNT(1) FROM hub_approval WHERE status = 'PENDING'")
    int countPending();

    /**
     * 取当前最大的审批单号数值部分。
     *
     * <p>只取后缀数字，因为单号形如 {@code APR-10001}；前缀变了也不影响排序。
     * 用 {@code CAST(... AS UNSIGNED)} 而不是字符串比较 ——
     * 字符串比较会把 {@code APR-9999} 排在 {@code APR-10000} 之后（"9"大于"1"），
     * 单量一旦过万就会撞号。
     *
     * @return 最大序号；表里没有数据时返回 NULL
     */
    @Select("SELECT MAX(CAST(SUBSTRING(approval_no, 5) AS UNSIGNED)) FROM hub_approval")
    Long selectMaxNo();

    /**
     * 状态迁移（带条件）。
     *
     * <p>用 {@code WHERE status = #{from}} 而不是只按 id 更新：这是乐观锁 ——
     * 两个管理员同时点"批准"和"驳回"时，只有先到的那个生效，
     * 后到的返回影响行数 0，调用方据此提示"已被处理"。
     * 不加这个条件的话后一个会静默覆盖前一个的结论。
     */
    @Update("UPDATE hub_approval SET status = #{to}, decided_by = #{by}, decided_at = NOW(3), "
            + "decision_note = #{note}, updated_at = NOW(3) "
            + "WHERE id = #{id} AND status = #{from}")
    int transit(@Param("id") Long id,
                @Param("from") String from,
                @Param("to") String to,
                @Param("by") String by,
                @Param("note") String note);

    /**
     * 往已有单子的详情里追加一条后续请求。
     *
     * <p><b>为什么需要它</b>：一次执行里 Agent 可能连着请求同一类动作（比如连问五次
     * {@code docker compose logs}）。按"每条命令一张单"的做法会生成五张单，
     * 人得点五次，而它们其实是同一个决定。现在按"一次执行 + 一条命中规则"聚合，
     * 后续命令追加进同一张单的详情，批准一次全部放行。
     *
     * <p>{@code AND status = 'PENDING'} 不能省：已经批过的单子再改详情，
     * 就等于篡改了人当时看到的东西。影响行数为 0 时调用方应当忽略这次追加。
     */
    @Update("UPDATE hub_approval SET detail = CONCAT(COALESCE(detail, ''), #{addition}), "
            + "updated_at = NOW(3) WHERE id = #{id} AND status = 'PENDING'")
    int appendDetail(@Param("id") Long id, @Param("addition") String addition);

    /**
     * 这次执行里、因同一条规则而挂起的那张待审批单。
     *
     * <p>取最新的一张：万一同一次执行里已经有多张（聚合上线前建的），
     * 往最新那张上追加最贴近"人正在看的就是这张"。
     *
     * <p>{@code matched_rule} 存的是 PermissionPolicy 给出的规则原文，
     * 同一条规则每次产出的文本是稳定的，直接等值比较即可。
     */
    @Select("SELECT * FROM hub_approval WHERE run_id = #{runId} AND matched_rule = #{rule} "
            + "AND status = 'PENDING' ORDER BY id DESC LIMIT 1")
    Approval selectPendingByRunAndRule(@Param("runId") Long runId, @Param("rule") String rule);

    /** 把到点还没处理的单子置为 EXPIRED，返回影响行数。 */
    @Update("UPDATE hub_approval SET status = 'EXPIRED', decided_by = 'SYSTEM', decided_at = NOW(3), "
            + "decision_note = '超过审批时限，自动过期', updated_at = NOW(3) "
            + "WHERE status = 'PENDING' AND expire_at IS NOT NULL AND expire_at < NOW(3)")
    int expireOverdue();
}
