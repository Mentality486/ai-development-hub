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

    /** 把到点还没处理的单子置为 EXPIRED，返回影响行数。 */
    @Update("UPDATE hub_approval SET status = 'EXPIRED', decided_by = 'SYSTEM', decided_at = NOW(3), "
            + "decision_note = '超过审批时限，自动过期', updated_at = NOW(3) "
            + "WHERE status = 'PENDING' AND expire_at IS NOT NULL AND expire_at < NOW(3)")
    int expireOverdue();
}
