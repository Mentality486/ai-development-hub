package com.aihub.system.mapper;

import com.aihub.system.llm.LlmUsage;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 大模型用量明细。
 *
 * <p>只做两件事：写一行、按维度聚合读。没有 update/delete ——
 * 用量是既成事实，改它就是自欺欺人。
 */
@Mapper
public interface LlmUsageMapper {

    @Insert("INSERT INTO hub_llm_usage (provider, model, scene, user_id, project_id, session_key, "
            + "prompt_tokens, completion_tokens, total_tokens, cached_tokens, context_window, "
            + "duration_ms, ok, error) VALUES (#{provider}, #{model}, #{scene}, #{userId}, #{projectId}, "
            + "#{sessionKey}, #{promptTokens}, #{completionTokens}, #{totalTokens}, #{cachedTokens}, "
            + "#{contextWindow}, #{durationMs}, #{ok}, #{error})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(LlmUsage u);

    /** 某个会话最近一次调用的 promptTokens = 那段对话当前的上下文长度。 */
    @Select("SELECT prompt_tokens AS promptTokens, context_window AS contextWindow, model, "
            + "created_at AS createdAt FROM hub_llm_usage "
            + "WHERE session_key = #{sessionKey} ORDER BY id DESC LIMIT 1")
    Map<String, Object> lastOfSession(@Param("sessionKey") String sessionKey);

    /**
     * 按模型汇总。
     *
     * <p>{@code since} 为 null 表示不限时间。聚合结果只用于展示，
     * 不做任何"配额"判断 —— 判断配额要在调用前拦，事后算等于没算。
     */
    @Select("<script>"
            + "SELECT model, provider, COUNT(*) AS calls, "
            + "COALESCE(SUM(prompt_tokens),0) AS promptTokens, "
            + "COALESCE(SUM(completion_tokens),0) AS completionTokens, "
            + "COALESCE(SUM(total_tokens),0) AS totalTokens, "
            + "COALESCE(SUM(cached_tokens),0) AS cachedTokens, "
            + "COALESCE(MAX(total_tokens),0) AS maxTotalTokens, "
            + "COALESCE(ROUND(AVG(duration_ms)),0) AS avgDurationMs, "
            + "SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END) AS failures "
            + "FROM hub_llm_usage "
            + "<where><if test='since != null'>created_at &gt;= #{since}</if></where> "
            + "GROUP BY model, provider ORDER BY totalTokens DESC"
            + "</script>")
    List<Map<String, Object>> byModel(@Param("since") LocalDateTime since);

    /** 按场景汇总：对话 / 看图 / 自检各花了多少。 */
    @Select("<script>"
            + "SELECT scene, COUNT(*) AS calls, "
            + "COALESCE(SUM(prompt_tokens),0) AS promptTokens, "
            + "COALESCE(SUM(completion_tokens),0) AS completionTokens, "
            + "COALESCE(SUM(total_tokens),0) AS totalTokens "
            + "FROM hub_llm_usage "
            + "<where><if test='since != null'>created_at &gt;= #{since}</if></where> "
            + "GROUP BY scene ORDER BY totalTokens DESC"
            + "</script>")
    List<Map<String, Object>> byScene(@Param("since") LocalDateTime since);

    /** 按人汇总。user_id 为 NULL 的是系统级调用（自检、巡检），单独聚合出来。 */
    @Select("<script>"
            + "SELECT u.user_id AS userId, COALESCE(s.display_name, s.username, '系统') AS userName, "
            + "COUNT(*) AS calls, COALESCE(SUM(u.total_tokens),0) AS totalTokens "
            + "FROM hub_llm_usage u LEFT JOIN sys_user s ON s.id = u.user_id "
            + "<where><if test='since != null'>u.created_at &gt;= #{since}</if></where> "
            + "GROUP BY u.user_id, s.display_name, s.username ORDER BY totalTokens DESC"
            + "</script>")
    List<Map<String, Object>> byUser(@Param("since") LocalDateTime since);

    /** 按天汇总，给趋势图。没有数据的日子由前端补 0。 */
    @Select("SELECT DATE(created_at) AS day, COUNT(*) AS calls, "
            + "COALESCE(SUM(prompt_tokens),0) AS promptTokens, "
            + "COALESCE(SUM(completion_tokens),0) AS completionTokens, "
            + "COALESCE(SUM(total_tokens),0) AS totalTokens "
            + "FROM hub_llm_usage WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL #{days} DAY) "
            + "GROUP BY DATE(created_at) ORDER BY day")
    List<Map<String, Object>> byDay(@Param("days") int days);

    /** 累计总览：一共多少次、多少 token、多少失败。 */
    @Select("<script>"
            + "SELECT COUNT(*) AS calls, COALESCE(SUM(prompt_tokens),0) AS promptTokens, "
            + "COALESCE(SUM(completion_tokens),0) AS completionTokens, "
            + "COALESCE(SUM(total_tokens),0) AS totalTokens, "
            + "COALESCE(SUM(cached_tokens),0) AS cachedTokens, "
            + "SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END) AS failures, "
            + "COUNT(DISTINCT session_key) AS sessions "
            + "FROM hub_llm_usage "
            + "<where><if test='since != null'>created_at &gt;= #{since}</if></where>"
            + "</script>")
    Map<String, Object> totals(@Param("since") LocalDateTime since);

    /** 最近的调用明细，用于排查"这笔 token 花在哪了"。 */
    @Select("SELECT id, provider, model, scene, user_id AS userId, session_key AS sessionKey, "
            + "prompt_tokens AS promptTokens, completion_tokens AS completionTokens, "
            + "total_tokens AS totalTokens, context_window AS contextWindow, "
            + "duration_ms AS durationMs, ok, error, created_at AS createdAt "
            + "FROM hub_llm_usage ORDER BY id DESC LIMIT #{limit}")
    List<Map<String, Object>> recent(@Param("limit") int limit);
}
