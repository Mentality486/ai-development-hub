package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentRegistry;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface AgentRegistryMapper extends BaseMapper<AgentRegistry> {

    @Select("SELECT * FROM agent_registry WHERE agent_key = #{agentKey}")
    AgentRegistry selectByKey(String agentKey);

    @Select("SELECT * FROM agent_registry WHERE enabled = 1 ORDER BY id")
    List<AgentRegistry> selectEnabled();

    /**
     * 全部 Agent，含已停用的。
     *
     * <p>为什么需要这个：列表页曾经调 {@link #selectEnabled()}，于是"停用"等于从界面上消失，
     * 用户再也点不到"启用"把它拉回来——这是"停用下线了不能重新连接上线"的直接原因。
     * 管理页面必须能看到自己停用的东西。
     */
    @Select("SELECT * FROM agent_registry ORDER BY id")
    List<AgentRegistry> selectAll();

    /** 强制写入 model_override，允许写 NULL 表示"跟随全局默认"。 */
    @Update("UPDATE agent_registry SET model_override = #{model}, updated_at = NOW() WHERE id = #{id}")
    int updateModelOverride(@Param("id") Long id, @Param("model") String model);

    /** 单独写状态与错误信息，用于停用/启用这种"不经探测的状态变更"。 */
    @Update("UPDATE agent_registry SET status = #{status}, last_error = #{error}, "
            + "last_checked_at = NOW(), updated_at = NOW() WHERE id = #{id}")
    int updateStatusAndError(@Param("id") Long id,
                             @Param("status") String status,
                             @Param("error") String error);

    /**
     * 强制写入 model，允许写入 NULL。
     * MyBatis-Plus 的 updateById 会跳过 null 字段，清空字段必须走显式 SQL。
     */
    @Update("UPDATE agent_registry SET model = #{model}, updated_at = NOW() WHERE id = #{id}")
    int updateModel(@Param("id") Long id, @Param("model") String model);

    /**
     * 单独写信任级别。
     *
     * <p>用显式 SQL 而不是 {@code updateById}：后者会把整行字段都带上，
     * 而信任级别是"降低监管"的开关，改它的时候不该顺手把别人刚探测到的
     * status/last_error 用内存里的旧值覆盖回去。
     */
    @Update("UPDATE agent_registry SET trust_level = #{level}, updated_at = NOW() WHERE id = #{id}")
    int updateTrustLevel(@Param("id") Long id, @Param("level") String level);

    /**
     * 强制写入 last_error，允许写入 NULL 表示"现在没有错误"。
     *
     * <p><b>为什么必须单独一条 SQL</b>：探测成功时 {@code r.error()} 是 null，
     * 而 {@code updateById} 默认跳过 null 字段（FieldStrategy.NOT_NULL），
     * 于是上一次失败的错误信息会<b>永远挂在页面上</b>。
     * 实测后果：三个 Agent 明明都是 ONLINE，Codex 卡片上却还挂着一条
     * {@code "magpie knows no model \"deepseek-v4-pro\""} 的旧错误，
     * 让人以为它现在是坏的 —— 这种"看起来还在报错其实早好了"的假象最难排查。
     */
    @Update("UPDATE agent_registry SET last_error = #{error}, updated_at = NOW() WHERE id = #{id}")
    int updateLastError(@Param("id") Long id, @Param("error") String error);

    /**
     * 写入当前并发占用数。
     *
     * <p><b>这个字段以前没有任何写入方</b>：{@code current_sessions} 建表就有、
     * 仪表盘和调度打分都在读它，但全仓找不到一处 UPDATE。于是它恒为 0，
     * 而"忙碌数""可用数""负载 x/y"三个指标全部失真 —— 一个已经满载的 Agent
     * 在页面上仍然显示"空闲"，调度器也会继续把活派过去。
     *
     * <p>真正的占用事实在 {@code agent_session}（{@code status='BUSY'} 的行数），
     * 这里写的是它的投影。为什么不干脆删掉这一列：它被用在打分和看板上，
     * 每次读都去 COUNT 一遍会让列表页变成 N+1 查询。所以保留列，但必须有写入方。
     */
    @Update("UPDATE agent_registry SET current_sessions = #{n}, updated_at = NOW() WHERE id = #{id}")
    int updateCurrentSessions(@Param("id") Long id, @Param("n") int n);

    /**
     * 只在"当前状态确实是 from"时才改成 to。
     *
     * <p>用条件 UPDATE 而不是先读后写：探测线程和调度线程会同时改这一行，
     * 先读后写会把对方刚写的结果覆盖掉（典型后果是刚探测出的 ERROR 被
     * 一次并发的心跳刷回 ONLINE，于是页面显示在线、实际根本跑不起来）。
     *
     * <p>同时刷新 last_heartbeat_at —— 有真实执行在推进，本身就是"活着"的证据。
     */
    @Update("UPDATE agent_registry SET status = #{to}, last_heartbeat_at = NOW(), updated_at = NOW() "
            + "WHERE id = #{id} AND status = #{from}")
    int transitionStatus(@Param("id") Long id, @Param("from") String from, @Param("to") String to);
}
