package com.aihub.approval.service;

import com.aihub.approval.entity.Approval;
import com.aihub.approval.mapper.ApprovalActionMapper;
import com.aihub.approval.mapper.ApprovalMapper;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批单有效期是否跟着「系统配置」走。
 *
 * <p>这个值单独拎出来测，因为它是<b>会自己让单据失效</b>的参数：配错了要么
 * 单子还没人看就作废（用户以为没人管），要么挂起的执行长时间占着 Agent 会话。
 * 而且它只在建单那一刻算一次，事后看数据库里的 expire_at 根本看不出用的哪套配置。
 */
class ApprovalExpireConfigTest {

    private static ObjectProvider<SettingReader> provider(Integer minutes) {
        SettingReader reader = new SettingReader() {
            @Override
            public int intValue(String key, int fallback) {
                if (!SettingKeys.APPROVAL_EXPIRE_MINUTES.equals(key) || minutes == null) {
                    return fallback;
                }
                return minutes;
            }

            @Override
            public boolean boolValue(String key, boolean fallback) {
                return fallback;
            }
        };
        return new ObjectProvider<>() {
            @Override
            public SettingReader getObject(Object... args) {
                return reader;
            }

            @Override
            public SettingReader getIfAvailable() {
                return reader;
            }

            @Override
            public SettingReader getIfUnique() {
                return reader;
            }

            @Override
            public SettingReader getObject() {
                return reader;
            }
        };
    }

    private ApprovalService serviceWith(Integer minutes) {
        ApprovalMapper mapper = mock(ApprovalMapper.class);
        when(mapper.selectByDedupKey(anyString())).thenReturn(null);
        // insert 时把自增主键回填，和 MyBatis-Plus 的行为一致
        when(mapper.insert(org.mockito.ArgumentMatchers.<Approval>any())).thenAnswer(inv -> {
            Approval a = inv.getArgument(0);
            a.setId(1L);
            return 1;
        });
        ApprovalActionMapper actionMapper = mock(ApprovalActionMapper.class);
        return new ApprovalService(mapper, actionMapper, provider(minutes));
    }

    private Approval create(ApprovalService svc) {
        return svc.request("SHELL", "rm -rf build", "-", Approval.RISK_HIGH, "-",
                Approval.REQUESTER_AGENT, "claude-code", null, null, null, null, null, null);
    }

    @Test
    @DisplayName("配成 10 分钟时，单据按 10 分钟算过期")
    void usesConfiguredMinutes() {
        Approval a = create(serviceWith(10));
        long minutes = java.time.Duration.between(LocalDateTime.now(), a.getExpireAt()).toMinutes();
        assertThat(minutes).isBetween(8L, 10L);
    }

    @Test
    @DisplayName("没配 SettingReader 时退回 30 分钟默认值")
    void fallsBackToDefault() {
        ApprovalService svc = new ApprovalService(mock(ApprovalMapper.class), mock(ApprovalActionMapper.class));
        Approval a = create(svc);
        long minutes = java.time.Duration.between(LocalDateTime.now(), a.getExpireAt()).toMinutes();
        assertThat(minutes).isBetween(28L, 30L);
    }

    @Test
    @DisplayName("配置被写成 0 时不产生永不过期的单据")
    void zeroDoesNotMeanNeverExpire() {
        Approval a = create(serviceWith(0));
        // 0 分钟会让 expireAt == now，等于刚建就过期，同样不可接受
        assertThat(a.getExpireAt()).isAfter(LocalDateTime.now().plusMinutes(1));
    }

    @Test
    @DisplayName("调用方显式传了分钟数时以显式值为准")
    void explicitArgumentWins() {
        Approval a = create(serviceWith(10));
        // 上面已覆盖 null 分支；这里确认显式传值不被配置覆盖
        Approval b = serviceWith(10).request("SHELL", "t", "-", Approval.RISK_HIGH, "-",
                Approval.REQUESTER_AGENT, "x", null, null, null, null, null, 5);
        long minutes = java.time.Duration.between(LocalDateTime.now(), b.getExpireAt()).toMinutes();
        assertThat(minutes).isBetween(3L, 5L);
        assertThat(a.getApprovalNo()).isNotBlank();
    }
}
