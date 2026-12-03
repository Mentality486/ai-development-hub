package com.aihub.task.workflow;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 兜底引擎：没有任何可识别的构建系统时，明确说"没验"，而不是假装成功。
 *
 * <p>这条分支是<b>必须存在</b>的。原来的实现在找不到 {@code pom.xml} 时
 * 记 SKIPPED 后照样进 SUCCESS，界面上显示"成功"而一个字节都没编译过——
 * 实测踩到过：{@code mgiot-pms} 的 pom 在 {@code pms-server/} 子目录，
 * 根目录没有，验收一直是 SKIPPED。这类"看起来验收了"比明确失败更危险。
 *
 * <p>所以这里保留 SKIPPED（不判失败：纯文档任务本来就没有可编译的东西），
 * 但把原因写清楚，让看报告的人知道"这次没验证过"。
 */
@Component
public class FallbackWorkflowEngine implements WorkflowEngine {

    @Override
    public String name() {
        return "fallback";
    }

    @Override
    public String displayName() {
        return "无构建系统（仅记录改动）";
    }

    /**
     * 保证它永远排在最后：{@link #supports} 恒为 true，
     * 优先级一旦低于别的引擎就会把它们全挡住。
     */
    @Override
    public int priority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public boolean supports(WorkflowContext ctx) {
        return true;
    }

    @Override
    public VerifyResult verify(WorkflowContext ctx, CommandRunner runner) {
        return VerifyResult.skipped(
                "未配置构建命令且未找到可编译的工程，未执行编译",
                List.of(VerifyResult.LogLine.warn("BUILD",
                        "工作目录及一级子目录下都没有 pom.xml / package.json，且项目未配置构建命令。"
                                + "未执行编译 —— 结果记为 SKIPPED，不代表已验证")));
    }
}
