package com.aihub.system.user;

import com.aihub.common.TeamLeadReader;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 把 {@link UserService#isTeamLead} 适配成 hub-common 的只读接口。
 *
 * <p>存在的唯一原因是模块方向：{@code hub-project} 与 {@code hub-task}
 * 要按人裁剪可见范围，但不能依赖 {@code hub-system}。只做转发，不加逻辑 ——
 * "什么是团队长"必须只有一处定义，否则迟早出现"页面上能看、派活时被拒"。
 */
@Component
@RequiredArgsConstructor
public class TeamLeadReaderImpl implements TeamLeadReader {

    private final UserService userService;

    @Override
    public boolean isTeamLead(Long userId) {
        return userId != null && userService.isTeamLead(userId);
    }
}
