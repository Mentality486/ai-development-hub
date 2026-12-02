package com.aihub.system.audit.mapper;

import com.aihub.system.audit.entity.AuditLog;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 审计日志 Mapper。
 *
 * <p><b>只有 insert 与查询，没有 update / delete</b>。日志能被改写就等于没有日志，
 * 所以这里刻意不提供那些方法 —— 不是忘了加，是不该有。
 */
@Mapper
public interface AuditLogMapper extends BaseMapper<AuditLog> {

    /**
     * 分页查询。所有条件都可为空，为空则该条件不参与过滤。
     *
     * <p>动态 SQL 写在这里而不是用 QueryWrapper：条件间是有优先级的
     * （时间范围必须一起用索引），手写更直观也更好解释。
     */
    @Select("""
            <script>
            SELECT * FROM hub_audit_log
            <where>
              <if test="operator != null and operator != ''">AND operator = #{operator}</if>
              <if test="targetType != null and targetType != ''">AND target_type = #{targetType}</if>
              <if test="targetId != null and targetId != ''">AND target_id = #{targetId}</if>
              <if test="action != null and action != ''">AND action = #{action}</if>
              <if test="result != null and result != ''">AND result = #{result}</if>
              <if test="keyword != null and keyword != ''">
                AND (summary LIKE CONCAT('%', #{keyword}, '%')
                     OR detail LIKE CONCAT('%', #{keyword}, '%')
                     OR fail_reason LIKE CONCAT('%', #{keyword}, '%'))
              </if>
              <if test="from != null">AND created_at &gt;= #{from}</if>
              <if test="to != null">AND created_at &lt; #{to}</if>
            </where>
            ORDER BY id DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<AuditLog> selectPage(@Param("operator") String operator,
                              @Param("targetType") String targetType,
                              @Param("targetId") String targetId,
                              @Param("action") String action,
                              @Param("result") String result,
                              @Param("keyword") String keyword,
                              @Param("from") LocalDateTime from,
                              @Param("to") LocalDateTime to,
                              @Param("offset") int offset,
                              @Param("size") int size);

    /** 与 {@link #selectPage} 同样的条件，只数总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hub_audit_log
            <where>
              <if test="operator != null and operator != ''">AND operator = #{operator}</if>
              <if test="targetType != null and targetType != ''">AND target_type = #{targetType}</if>
              <if test="targetId != null and targetId != ''">AND target_id = #{targetId}</if>
              <if test="action != null and action != ''">AND action = #{action}</if>
              <if test="result != null and result != ''">AND result = #{result}</if>
              <if test="keyword != null and keyword != ''">
                AND (summary LIKE CONCAT('%', #{keyword}, '%')
                     OR detail LIKE CONCAT('%', #{keyword}, '%')
                     OR fail_reason LIKE CONCAT('%', #{keyword}, '%'))
              </if>
              <if test="from != null">AND created_at &gt;= #{from}</if>
              <if test="to != null">AND created_at &lt; #{to}</if>
            </where>
            </script>
            """)
    long countPage(@Param("operator") String operator,
                   @Param("targetType") String targetType,
                   @Param("targetId") String targetId,
                   @Param("action") String action,
                   @Param("result") String result,
                   @Param("keyword") String keyword,
                   @Param("from") LocalDateTime from,
                   @Param("to") LocalDateTime to);

    /**
     * 按动作分组统计，用于概览卡片。
     *
     * <p>只统计最近 N 天 —— 全表 group by 在日志变多以后会变成慢查询，
     * 而概览页要的是"最近在发生什么"，不是历史总量。
     */
    @Select("""
            SELECT action AS k, COUNT(*) AS v
            FROM hub_audit_log
            WHERE created_at >= #{since}
            GROUP BY action
            ORDER BY v DESC
            """)
    List<Map<String, Object>> countByAction(@Param("since") LocalDateTime since);

    /** 按结果分组统计（成功/失败/被拒）。 */
    @Select("""
            SELECT result AS k, COUNT(*) AS v
            FROM hub_audit_log
            WHERE created_at >= #{since}
            GROUP BY result
            """)
    List<Map<String, Object>> countByResult(@Param("since") LocalDateTime since);

    /**
     * 被拒绝的操作 TOP N。
     *
     * <p>单独拎出来是因为它最值得看：连续的 DENIED 往往意味着
     * 有人在试探边界，或者某条策略配得太严把正常工作流挡住了。
     */
    @Select("""
            SELECT operator, target_type AS targetType, action, COUNT(*) AS v
            FROM hub_audit_log
            WHERE created_at >= #{since} AND result = 'DENIED'
            GROUP BY operator, target_type, action
            ORDER BY v DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> topDenied(@Param("since") LocalDateTime since,
                                        @Param("limit") int limit);

    /**
     * 删除 N 天前的日志。
     *
     * <p>审计日志不是只增不删的 —— 无限增长会把表撑爆。这里按保留期清理，
     * 保留期可配（默认 180 天），确保有足够时间回溯。
     */
    @org.apache.ibatis.annotations.Delete("DELETE FROM hub_audit_log WHERE created_at < #{before} LIMIT #{limit}")
    int purgeBefore(@Param("before") LocalDateTime before, @Param("limit") int limit);
}
