package com.aihub.agent.mapper;

import com.aihub.agent.entity.AgentRun;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface AgentRunMapper extends BaseMapper<AgentRun> {

    @Select("SELECT * FROM agent_run WHERE run_no = #{runNo}")
    AgentRun selectByNo(String runNo);

    @Select("SELECT * FROM agent_run ORDER BY id DESC LIMIT #{limit}")
    List<AgentRun> selectRecent(int limit);

    @Select("SELECT * FROM agent_run WHERE session_id = #{sessionId} ORDER BY id DESC LIMIT #{limit}")
    List<AgentRun> selectBySession(Long sessionId, int limit);

    @Select("SELECT COUNT(*) FROM agent_run WHERE status = 'RUNNING'")
    int countRunning();

    /**
     * 插入后按自增主键回填对外编号。
     *
     * <p>为什么不用内存计数器：原子变量重启就归零，第二次运行必然撞 uk_agent_run_no
     * （实测报 Duplicate entry 'RUN-10001'）。改用主键推导后，编号在数据库层面天然唯一，
     * 重启、并发、多实例都不会重号。
     */
    @Update("UPDATE agent_run SET run_no = #{runNo} WHERE id = #{id}")
    int updateRunNo(@Param("id") Long id, @Param("runNo") String runNo);

    /**
     * 记下本轮在等哪张审批单。
     *
     * <p>必须在回话之前落库：Agent 收到 cancelled 后几秒内就收尾，
     * run 进终态、上下文出表，调度器两秒一次轮询很容易错过内存标记，
     * 表现就是"在等审批的任务被判成执行未成功"。
     */
    @Update("UPDATE agent_run SET pending_approval_no = #{no}, updated_at = NOW(3) WHERE id = #{id}")
    int setPendingApproval(@Param("id") Long id, @Param("no") String no);

    @Select("SELECT pending_approval_no FROM agent_run WHERE id = #{id}")
    String selectPendingApproval(@Param("id") Long id);

    /**
     * 统计口径：成功/失败只算终态，取消与超时不算成功也不算失败。
     *
     * <p>参数必须整体以 {@code run.} 前缀引用：`#{inTok}` 这种别名 MyBatis 解析不出
     * （实测报 `There is no getter for property named 'inTok' in 'class com.aihub.agent.entity.AgentRun'`），
     * 它只会按实体属性名取值。
     */
    @Update("UPDATE agent_run SET status = #{run.status}, stop_reason = #{run.stopReason}, output = #{run.output}, "
            + "error = #{run.error}, input_tokens = #{run.inputTokens}, output_tokens = #{run.outputTokens}, "
            + "total_tokens = #{run.totalTokens}, cost_amount = #{run.costAmount}, "
            + "files_changed = #{run.filesChanged}, added_lines = #{run.addedLines}, "
            + "deleted_lines = #{run.deletedLines}, out_of_bound_files = #{run.outOfBoundFiles}, "
            + "finished_at = NOW(3), duration_ms = #{run.durationMs}, updated_at = NOW(3) "
            + "WHERE id = #{run.id}")
    int finish(@Param("run") AgentRun run);

    /**
     * 启动时把残留的 RUNNING/QUEUED 记录标为 FAILED。
     * 理由：Hub 重启会杀掉所有 ACP 子进程，内存里没有任何东西能再推进这些 run，
     * 若留在 RUNNING 会让"当前运行数"永久虚高。
     */
    @Update("UPDATE agent_run SET status = 'FAILED', error = 'Hub 重启导致执行中断', "
            + "finished_at = NOW(3), updated_at = NOW(3) WHERE status IN ('RUNNING','QUEUED')")
    int markOrphansFailed();
}
