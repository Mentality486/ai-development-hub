package com.aihub.memory.mapper;

import com.aihub.memory.entity.Memory;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface MemoryMapper extends BaseMapper<Memory> {

    /**
     * 按层取记忆，重要度倒序、新的在前。
     *
     * <p>limit 由调用方给：拼 prompt 时取前 N 条，列表页另走 {@link #page}。
     * 排序用 importance DESC, updated_at DESC —— 同重要度时"最近更新"更可能相关。
     */
    @Select("""
            SELECT * FROM hub_memory
            WHERE scope = #{scope} AND scope_key = #{scopeKey} AND status = 'ACTIVE'
            ORDER BY importance DESC, updated_at DESC
            LIMIT #{limit}
            """)
    List<Memory> selectActive(@Param("scope") String scope,
                              @Param("scopeKey") String scopeKey,
                              @Param("limit") int limit);

    /**
     * 取某一层的"通用"记忆（scope_key 为空串）。
     *
     * <p>用于「任何项目都适用的规则」这类——比如"这个团队一律用 JDK 21"。
     * 单独一个方法而不是让调用方传空串，是因为空串容易和"忘了传"混淆。
     */
    @Select("""
            SELECT * FROM hub_memory
            WHERE scope = #{scope} AND scope_key = '' AND status = 'ACTIVE'
            ORDER BY importance DESC, updated_at DESC
            LIMIT #{limit}
            """)
    List<Memory> selectGeneric(@Param("scope") String scope, @Param("limit") int limit);

    /** 列表页：可按层/状态/关键词过滤。keyword 为 null 时不过滤。 */
    @Select("""
            <script>
            SELECT * FROM hub_memory
            <where>
              <if test="scope != null and scope != ''">AND scope = #{scope}</if>
              <if test="scopeKey != null and scopeKey != ''">AND scope_key = #{scopeKey}</if>
              <if test="status != null and status != ''">AND status = #{status}</if>
              <if test="keyword != null and keyword != ''">
                AND (title LIKE CONCAT('%', #{keyword}, '%')
                     OR content LIKE CONCAT('%', #{keyword}, '%')
                     OR tags LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </where>
            ORDER BY importance DESC, updated_at DESC
            LIMIT #{offset}, #{size}
            </script>
            """)
    List<Memory> selectPage(@Param("scope") String scope,
                            @Param("scopeKey") String scopeKey,
                            @Param("status") String status,
                            @Param("keyword") String keyword,
                            @Param("offset") int offset,
                            @Param("size") int size);

    /** 与 {@link #selectPage} 同条件的总数。 */
    @Select("""
            <script>
            SELECT COUNT(*) FROM hub_memory
            <where>
              <if test="scope != null and scope != ''">AND scope = #{scope}</if>
              <if test="scopeKey != null and scopeKey != ''">AND scope_key = #{scopeKey}</if>
              <if test="status != null and status != ''">AND status = #{status}</if>
              <if test="keyword != null and keyword != ''">
                AND (title LIKE CONCAT('%', #{keyword}, '%')
                     OR content LIKE CONCAT('%', #{keyword}, '%')
                     OR tags LIKE CONCAT('%', #{keyword}, '%'))
              </if>
            </where>
            </script>
            """)
    long countPage(@Param("scope") String scope,
                   @Param("scopeKey") String scopeKey,
                   @Param("status") String status,
                   @Param("keyword") String keyword);

    /**
     * 记一次命中。
     *
     * <p>用显式 SQL 而非 updateById：那条路会跳过 null 字段，
     * 而这里要原子的 hit_count = hit_count + 1，在应用层读改写会有并发丢失。
     */
    @Update("""
            UPDATE hub_memory
            SET hit_count = hit_count + 1, last_hit_at = NOW()
            WHERE id = #{id}
            """)
    int markHit(@Param("id") Long id);

    /** 批量记命中（拼 prompt 时一次注入多条）。 */
    @Update("""
            <script>
            UPDATE hub_memory
            SET hit_count = hit_count + 1, last_hit_at = NOW()
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int markHits(@Param("ids") List<Long> ids);

    /** 各层条数统计，给页面上的分布图用。 */
    @Select("""
            SELECT scope AS k, COUNT(*) AS v FROM hub_memory
            WHERE status = 'ACTIVE' GROUP BY scope
            """)
    List<java.util.Map<String, Object>> countByScope();
}
