package com.aihub.agent.runtime;

import java.time.LocalDateTime;

/**
 * 执行过程中的一条事件。
 *
 * <p>同一个对象既用于 SSE 推给浏览器，也用于落库到 agent_run_log，
 * 避免"推给前端的和存下来的不是同一份东西"这类典型不一致。
 */
public record RunEvent(
        int seq,
        String kind,
        String content,
        LocalDateTime at
) {
    public static RunEvent of(int seq, String kind, String content) {
        return new RunEvent(seq, kind, content, LocalDateTime.now());
    }
}
