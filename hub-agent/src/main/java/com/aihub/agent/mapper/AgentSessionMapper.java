package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentSession;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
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
     * 按 agentKey 数还开着的会话。闲置进程回收器用它判断"这个进程还有没有理由留着"。
     *
     * <p>判据用 agentKey 而不是 agent_id：进程池也是按 agentKey 索引的，
     * 两边必须用同一把钥匙，否则注册表里 id 变了就会出现"池认为该关、库里认为还开着"。
     */
    @Select("SELECT COUNT(*) FROM agent_session WHERE agent_key = #{agentKey} AND status IN ('CREATED','ACTIVE','BUSY')")
    int selectOpenByKey(String agentKey);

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
     * 同 {@link #updateStatus}，但顺带把 {@code last_active_at} 推到当下。
     *
     * <p>专门给"一轮执行刚结束"用。原来的 {@code updateStatus} 不动 last_active_at，
     * 而它只在 {@code bumpRunCount}（run 开始那一刻）被写过一次 —— 于是一个跑了
     * 30 分钟的会话，收尾时 last_active_at 还停在半小时前，闲置回收器一看就以为
     * 它闲了半小时，刚跑完就被关掉。回收判据必须量的是"上一次活动"，不是"上一次开始"。
     *
     * <p><b>{@code AND status <> 'CLOSED'}</b>：这一条是防"复活"的。
     * 任务取消时 {@code interruptRunning} 只是发了个 {@code session/cancel} 通知，
     * run 线程要过一会儿才真正走到 finally；而收尾流程已经在那边把会话关掉了。
     * 没有这个条件的话，finally 会把 CLOSED 又写回 ACTIVE —— 一条已经被关掉的会话
     * 重新变成打开的，泄漏原样回来，而且页面显示它"从未关闭过"。
     */
    @Update("UPDATE agent_session SET status = #{status}, last_error = #{error}, "
            + "last_active_at = NOW(3), updated_at = NOW(3) "
            + "WHERE id = #{id} AND status <> 'CLOSED'")
    int updateStatusTouch(@Param("id") Long id, @Param("status") String status, @Param("error") String error);

    /**
     * 挑出闲置的会话：状态 ACTIVE（没有 run 在跑）且最后一次活动早于给定时刻。
     *
     * <p>为什么不连 BUSY 一起挑：BUSY 意味着有一个 run 真的在跑，
     * 关掉它等于把正在干活的会话从脚下抽走。BUSY 的清理只该由任务收尾或重启来做。
     */
    @Select("SELECT * FROM agent_session WHERE status = 'ACTIVE' AND last_active_at < #{before} "
            + "ORDER BY last_active_at ASC LIMIT #{limit}")
    List<AgentSession> selectIdle(@Param("before") LocalDateTime before, @Param("limit") int limit);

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
