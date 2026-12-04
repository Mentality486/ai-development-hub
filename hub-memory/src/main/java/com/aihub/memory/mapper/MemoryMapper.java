package com.aihub.memory.mapper;

import com.aihub.memory.entity.Memory;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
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

    /**
     * 按「层 + 归属键 + 标题」找唯一那条，供"固定标题覆盖写"用。
     *
     * <p>为什么不给 (scope, scope_key, title) 加唯一索引：标题是用户可编辑的，
     * 加唯一约束会让「两个人各自建一条同名记忆」直接报数据库错误，
     * 而那是完全合理的操作。这里的覆盖写只服务系统自己产出的那几条固定标题
     * （任务复盘、任务战绩、最近交付、中枢运行概况），宁可多查一次也不动表结构。
     *
     * <p>取 {@code id} 最小的那条：万一历史上已经因为并发插入留下了重复，
     * 每次都写同一条才不会出现"越写越多"。
     */
    @Select("""
            SELECT * FROM hub_memory
            WHERE scope = #{scope} AND scope_key = #{scopeKey} AND title = #{title}
            ORDER BY id ASC
            LIMIT 1
            """)
    Memory selectByTitle(@Param("scope") String scope,
                         @Param("scopeKey") String scopeKey,
                         @Param("title") String title);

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

    /**
     * 删掉某个用户键下的个人记忆。
     *
     * <p><b>为什么必须删而不是留着</b>：{@code hub_memory.created_by} 存的是
     * <b>登录名</b>（varchar），{@code scope_key} 也存在同一个登录名上。
     * 账号删了，这条 key 就再也没人能读到 —— 看起来是死数据。
     * 但登录名会被重新使用：新建一个同名账号（"换个人接手这个岗位"是很常见的
     * 需求），他登录后 {@code recall(userKey="lizhuozhuang", ...)} 会立刻
     * 读到自己前任的偏好、口头禅、甚至被记下来的项目细节。
     * 这不是"残留垃圾"，是<b>跨人信息泄露</b>，而且是静默的。
     *
     * <p>只删 {@code SCOPE_USER}：PROJECT / AGENT / SYSTEM 层的记忆是团队资产，
     * 归这个用户创建只是来历，不该跟着人走。
     */
    @Delete("DELETE FROM hub_memory WHERE scope = 'USER' AND scope_key = #{userKey}")
    int deleteUserScoped(@Param("userKey") String userKey);
}
