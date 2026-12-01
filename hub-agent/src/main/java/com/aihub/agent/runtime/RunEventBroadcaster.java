package com.aihub.agent.runtime;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 执行事件的 SSE 广播器。
 *
 * <p>前端连上某个 run 时，先把已落库的历史事件回放一遍，再接收实时事件，
 * 这样"刷新页面不丢日志"。回放与实时的分界靠 seq：订阅时记录当前最大 seq，
 * 小于等于它的事件视为已回放，不再重复推。
 */
@Component
public class RunEventBroadcaster {

    /** runId -> 订阅者 */
    private final Map<Long, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    /** runId -> 已结束标记，用于提示前端可以断开 */
    private final Map<Long, Boolean> finished = new ConcurrentHashMap<>();

    public SseEmitter subscribe(Long runId) {
        // 0L = 不超时。单个 Agent 执行可能跑很久，超时该由执行器控制而不是 HTTP 层
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(runId, emitter));
        emitter.onTimeout(() -> remove(runId, emitter));
        emitter.onError(e -> remove(runId, emitter));
        return emitter;
    }

    public void publish(RunEvent event, Long runId) {
        List<SseEmitter> list = emitters.get(runId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event()
                        .name(event.kind())
                        .id(String.valueOf(event.seq()))
                        .data(event));
            } catch (IOException | IllegalStateException e) {
                // 浏览器断开是常态，不是错误
                remove(runId, emitter);
            }
        }
    }

    /** 执行结束：通知所有订阅者并关闭连接。 */
    public void complete(Long runId) {
        finished.put(runId, Boolean.TRUE);
        List<SseEmitter> list = emitters.remove(runId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // 已经断开的连接，忽略
            }
        }
    }

    public boolean isFinished(Long runId) {
        return finished.containsKey(runId);
    }

    private void remove(Long runId, SseEmitter emitter) {
        List<SseEmitter> list = emitters.get(runId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(runId);
            }
        }
    }
}
