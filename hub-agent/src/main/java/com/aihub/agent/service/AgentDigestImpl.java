package com.aihub.agent.service;

import com.aihub.agent.entity.AgentCapability;
import com.aihub.agent.entity.AgentRegistry;
import com.aihub.agent.entity.AgentStatus;
import com.aihub.agent.mapper.AgentCapabilityMapper;
import com.aihub.agent.mapper.AgentRegistryMapper;
import com.aihub.common.AgentDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 执行 Agent 清单的提示词实现 —— 用库里的真实状态，不用写死的字符串。
 *
 * <p><b>这一段以前是硬编码的</b>：
 * <pre>
 * - Claude Code：Java / Spring Boot 开发、复杂重构、代码阅读、架构分析
 * - Codex CLI：代码实现、Bug 修复、代码审查、自动化测试、逻辑验证
 * - OpenCode：辅助开发、多模型代码任务、代码分析
 * </pre>
 * 它有三个后果，每一个都在真实对话里出现过：
 * <ol>
 *   <li><b>说了不存在的能力</b>：某个 Agent 没认证 / 离线时，小明照样承诺"我派给 Codex"，
 *       然后任务失败，用户以为系统坏了。</li>
 *   <li><b>能力配置页成了摆设</b>：用户在页面上把权重从 95 调到 20，
 *       提示词不变，小明还在照旧推荐它。改配置看不到效果，等于没有这个功能。</li>
 *   <li><b>新增 Agent 不生效</b>：以后接入第四个 Agent，提示词里根本不会出现。</li>
 * </ol>
 *
 * <p><b>为什么按能力权重排序而不是按 id</b>：用户在能力页调权重，
 * 想表达的就是"这类活优先给谁"。清单里排在前面的 Agent，
 * 模型自然会先想到 —— 排序本身就是一种调度倾向的表达。
 *
 * <p><b>为什么把状态写进去</b>：忙 / 离线 / 未认证必须让小明看见。
 * 它得能说出"Codex 正在跑别的活，这条要么等要么给 Claude Code"，
 * 而不是把活派过去再失败。
 *
 * <p><b>为什么读不到时返回空串而不是退回硬编码清单</b>：硬编码清单就是
 * 本类要修的东西。读不到时如实地少一节，比用假话填坑安全 ——
 * 假话会让小明承诺它其实做不到的事。
 */
@Component
public class AgentDigestImpl implements AgentDigest {

    private static final Logger log = LoggerFactory.getLogger(AgentDigestImpl.class);

    /**
     * 列多少个 Agent 的能力。
     *
     * <p>一个 Agent 有 10 条能力，三个 Agent 就是 30 行，已经占掉不少上下文。
     * 只列权重最高的前几条：低权重的那几条对"该派给谁"的判断没有帮助，
     * 却同样吃 token。
     */
    private static final int CAPS_PER_AGENT = 4;

    /** 能力权重低于这个值就不列了 —— 它表达的是"勉强能做"，列出来反而误导。 */
    private static final int MIN_WEIGHT = 40;

    private final AgentRegistryMapper registryMapper;
    private final AgentCapabilityMapper capabilityMapper;

    public AgentDigestImpl(AgentRegistryMapper registryMapper,
                           AgentCapabilityMapper capabilityMapper) {
        this.registryMapper = registryMapper;
        this.capabilityMapper = capabilityMapper;
    }

    @Override
    public String digest() {
        List<AgentRegistry> agents;
        try {
            // 用 selectAll 而不是 selectEnabled：停用的 Agent 也要让小明知道
            // "它存在但被关了"，否则用户问"为什么不用 OpenCode"它答不上来。
            agents = registryMapper.selectAll();
        } catch (RuntimeException e) {
            log.warn("读取 Agent 清单失败，本次提示词不带 Agent 列表：{}", e.getMessage());
            return "";
        }
        if (agents == null || agents.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        List<AgentRegistry> usable = new ArrayList<>();
        List<AgentRegistry> unusable = new ArrayList<>();
        for (AgentRegistry a : agents) {
            if (Boolean.FALSE.equals(a.getEnabled()) || AgentStatus.NOT_INSTALLED.equals(a.getStatus())) {
                unusable.add(a);
            } else {
                usable.add(a);
            }
        }

        if (usable.isEmpty()) {
            sb.append("当前没有任何可用的执行 Agent。\n");
            sb.append("用户派活时必须如实说明「现在没有可调度的 Agent」，");
            sb.append("不要答应下来。真正的故障排查可以是：确认 WSL 里装了 Claude Code / Codex / OpenCode，");
            sb.append("并在「Agent 管理」页确认它们能通过健康检查。\n");
            if (!unusable.isEmpty()) {
                sb.append("已登记但当前不可用：");
                sb.append(String.join("、", unusable.stream().map(AgentDigestImpl::nameOf).toList()));
                sb.append("\n");
            }
            return sb.toString();
        }

        for (AgentRegistry a : usable) {
            appendAgent(sb, a);
        }
        if (!unusable.isEmpty()) {
            sb.append("\n不可用的 Agent（存在但已停用或未安装，不要往里派活）：");
            sb.append(String.join("、", unusable.stream().map(AgentDigestImpl::nameOf).toList()));
            sb.append("\n");
        }
        return sb.toString();
    }

    private void appendAgent(StringBuilder sb, AgentRegistry a) {
        sb.append("- ").append(nameOf(a));
        String status = AgentStatus.label(a.getStatus());
        sb.append("（").append(status);
        // 忙的时候把并发占用写清楚：模型才知道"要不要等"
        if (a.getMaxConcurrency() != null && a.getMaxConcurrency() > 0) {
            int cur = a.getCurrentSessions() == null ? 0 : a.getCurrentSessions();
            sb.append("，").append(cur).append("/").append(a.getMaxConcurrency()).append(" 并发占用");
        }
        if (a.getVersion() != null && !a.getVersion().isBlank()) {
            sb.append("，v").append(a.getVersion());
        }
        sb.append("）");

        List<String> caps = capabilitiesOf(a);
        if (caps.isEmpty()) {
            // 没配能力不等于不能干活，但要如实说"没配"，让模型别过度承诺
            sb.append("：能力画像未配置");
        } else {
            sb.append("：").append(String.join("、", caps));
        }
        sb.append("\n");

        // 成功率只在有样本时写：成功率 0% 但一次都没跑过，写出来是误导
        int ok = a.getSuccessCount() == null ? 0 : a.getSuccessCount();
        int bad = a.getFailCount() == null ? 0 : a.getFailCount();
        if (ok + bad >= 3) {
            int rate = Math.round(ok * 100f / (ok + bad));
            sb.append("  历史成功率：").append(rate).append("%（").append(ok).append(" 成 / ")
                    .append(bad).append(" 败）\n");
        }
        if (a.getLastError() != null && !a.getLastError().isBlank()
                && (AgentStatus.ERROR.equals(a.getStatus()) || AgentStatus.OFFLINE.equals(a.getStatus()))) {
            sb.append("  最近错误：").append(abbreviate(a.getLastError(), 120)).append("\n");
        }
    }

    /**
     * 取一个 Agent 的能力名，按权重降序。
     *
     * <p>过滤掉 {@code supported=false}：那是用户在能力页明确关掉的，
     * 写进提示词等于推翻他的配置。
     */
    private List<String> capabilitiesOf(AgentRegistry a) {
        if (a.getId() == null) {
            return List.of();
        }
        List<AgentCapability> list;
        try {
            list = capabilityMapper.selectByAgentId(a.getId());
        } catch (RuntimeException e) {
            log.debug("读取 Agent {} 的能力失败，按未配置处理：{}", a.getAgentKey(), e.getMessage());
            return List.of();
        }
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
                .filter(c -> !Boolean.FALSE.equals(c.getSupported()))
                .filter(c -> c.getWeight() == null || c.getWeight() >= MIN_WEIGHT)
                .sorted(Comparator.comparingInt((AgentCapability c) ->
                        c.getWeight() == null ? 0 : c.getWeight()).reversed())
                .limit(CAPS_PER_AGENT)
                .map(c -> {
                    String n = c.getCapabilityName();
                    return n == null || n.isBlank() ? c.getCapabilityCode() : n;
                })
                .toList();
    }

    private static String nameOf(AgentRegistry a) {
        String d = a.getDisplayName();
        if (d != null && !d.isBlank()) {
            return d;
        }
        return a.getAgentKey() == null ? "未命名 Agent" : a.getAgentKey();
    }

    private static String abbreviate(String s, int max) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
