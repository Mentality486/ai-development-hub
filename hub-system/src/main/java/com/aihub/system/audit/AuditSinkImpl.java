package com.aihub.system.audit;

import com.aihub.common.AuditSink;
import org.springframework.stereotype.Component;

/**
 * 把 {@link AuditSink} 接到真实的 {@link AuditService} 上。
 *
 * <p>这个类存在的唯一原因是解耦：{@code hub-agent} 不能依赖 {@code hub-system}
 * （会成环），所以它只认 {@code hub-common} 里的 {@link AuditSink} 接口。
 * 由本类在启动时把实现塞进去。
 */
@Component
public class AuditSinkImpl implements AuditSink {

    private final AuditService auditService;

    public AuditSinkImpl(AuditService auditService) {
        this.auditService = auditService;
    }

    @Override
    public void denied(String action, String targetType, String targetId,
                       String summary, String reason) {
        auditService.denied(action, targetType, targetId, summary, reason);
    }

    @Override
    public void ok(String action, String targetType, String targetId,
                   String summary, String detail) {
        auditService.ok(action, targetType, targetId, summary, detail);
    }

    @Override
    public boolean available() {
        return true;
    }
}
