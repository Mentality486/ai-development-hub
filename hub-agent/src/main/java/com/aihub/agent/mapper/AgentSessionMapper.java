package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface AgentSessionMapper extends BaseMapper<AgentSession> {

    @Select("SELECT * FROM agent_session WHERE session_key = #{sessionKey}")
    AgentSession selectByKey(String sessionKey);

    @Select("SELECT * FROM agent_session ORDER BY id DESC LIMIT #{limit}")
    List<AgentSession> selectRecent(int limit);

    @Select("SELECT * FROM agent_session WHERE agent_id = #{agentId} AND status IN ('CREATED','ACTIVE','BUSY') ORDER BY id DESC")
    List<AgentSession> selectOpenByAgent(Long agentId);

    @Select("SELECT COUNT(*) FROM agent_session WHERE agent_id = #{agentId} AND status IN ('CREATED','ACTIVE','BUSY')")
    int countOpenByAgent(Long agentId);

    /**
     * 正在执行中的会话数。
     *
     * <p>并发上限必须按它判，不能按"打开了几条会话"判。实测踩过：
     * 在 A 目录建过一条闲置会话后，去 B 目录执行直接报
     * 「已达最大并发 1，请先关闭旧会话」——而那时根本没有任何任务在跑。
     * 并发上限约束的是"同时干几件事"，不是"历史上开过几条会话"。
     */
    @Select("SELECT COUNT(*) FROM agent_session WHERE agent_id = #{agentId} AND status = 'BUSY'")
    int countBusyByAgent(Long agentId);

    /** 会话关闭时显式置空 model/mode，避免 updateById 忽略 null 导致旧值残留。 */
    @Update("UPDATE agent_session SET status = #{status}, closed_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int closeSession(@Param("id") Long id, @Param("status") String status);

    @Update("UPDATE agent_session SET run_count = run_count + 1, last_active_at = NOW(3), updated_at = NOW(3) WHERE id = #{id}")
    int bumpRunCount(@Param("id") Long id);

    @Update("UPDATE agent_session SET status = #{status}, last_error = #{error}, updated_at = NOW(3) WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("error") String error);

    /**
     * 启动时把库里还开着的会话全部关掉。
     *
     * <p>理由（实测踩到）：ACP 会话的真实身份是子进程里的一个 sessionId，
     * 子进程随 Hub 退出而消失，库里那行记录却还是 ACTIVE。
     * Hub 重启后再拿旧 acpSessionId 发 prompt，Agent 会回
     * {@code Invalid params: session not found: ses_xxx}，而 run 会卡在 RUNNING 直到超时。
     * 因此启动时一律作废，让下次执行重新建会话。
     */
    @Update("UPDATE agent_session SET status = 'CLOSED', closed_at = NOW(3), updated_at = NOW(3), "
            + "last_error = 'Hub 重启，ACP 会话失效' WHERE status IN ('CREATED','ACTIVE','BUSY')")
    int closeAllOpenOnStartup();
}
