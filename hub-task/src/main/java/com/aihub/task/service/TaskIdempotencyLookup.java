package com.aihub.task.service;

import com.aihub.task.entity.HubTask;
import com.aihub.task.mapper.HubTaskMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 撞唯一键后回查已有任务。
 *
 * <p><b>为什么必须单独一个 bean，而不是在 {@code TaskService.create} 的 catch 里直接查</b>：
 * {@code create} 带 {@code @Transactional}，MySQL 默认隔离级别是 REPEATABLE READ，
 * 事务的读快照在第一次 SELECT 时就固定了。并发场景下另一个请求刚提交的行，
 * 在这个事务里<b>永远看不见</b> —— 于是 catch 里回查得到 null，只能把
 * {@code DuplicateKeyException} 原样抛出，用户看到"系统内部错误"。
 * 实测 12 个并发请求里仍有 5 个失败，就是这么来的。
 *
 * <p>用 {@code REQUIRES_NEW} 开一个独立事务，它会拿到新的读视图，
 * 才能看到别的请求刚提交的那条记录。
 *
 * <p>单独成类也是必须的：{@code @Transactional} 是代理触发的，
 * 在同一个类里自己调自己的方法不走代理，事务传播设置不会生效。
 */
@Service
public class TaskIdempotencyLookup {

    private final HubTaskMapper taskMapper;

    public TaskIdempotencyLookup(HubTaskMapper taskMapper) {
        this.taskMapper = taskMapper;
    }

    /**
     * 在新的只读事务里按 requestId 回查。
     *
     * @return 已有任务；确实不存在时返回 null
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public HubTask findByRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return null;
        }
        return taskMapper.selectOne(new QueryWrapper<HubTask>().eq("request_id", requestId));
    }
}
