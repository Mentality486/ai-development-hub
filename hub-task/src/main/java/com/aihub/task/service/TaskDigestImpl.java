package com.aihub.task.service;

import com.aihub.common.TaskDigest;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.task.entity.HubTask;
import com.aihub.task.entity.TaskStatus;
import com.aihub.task.mapper.HubTaskMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 任务清单的提示词实现。
 *
 * <p>这段文本会被拼进小明的 system prompt，所以每一行都在解决一个具体问题：
 * <ul>
 *   <li><b>写上任务号</b>：用户问"TASK-10018 改了什么"，小明要能把编号对上那句话。
 *       没有编号，它只能回答"我这边没有这条记录" —— 而那条任务就在库里躺着。</li>
 *   <li><b>写状态</b>：用户问"那个改完了吗"，小明要能说"还在跑"而不是"我不知道"。</li>
 *   <li><b>写失败原因</b>：失败的任务如果不带原因，小明只能说"失败了"，
 *       用户还得自己去翻日志 —— 而原因本来是它该替用户看一眼的东西。</li>
 *   <li><b>按人裁剪</b>：任务里带着需求原文，可能是别人项目的细节。</li>
 * </ul>
 *
 * <p><b>为什么要分成"进行中"和"最近结束"两段</b>：用户最常问的两件事
 * 是"现在跑到哪了"和"刚才那个成了吗"。混在一张表里按时间排，
 * 一个跑了三天的长任务会被昨晚十条快速任务挤到看不见的位置。
 *
 * <p><b>为什么查库失败时返回空串而不是抛异常</b>：这段文本是增强项。
 * 任务表读不到不该让整个对话不可用 —— 没有任务清单，小明退化成
 * "不记得派过什么"，但至少还能正常聊天。日志里 warn 一条，
 * 让排查的人知道"它记性差"是这个原因，而不是模型不行。
 */
@Component
public class TaskDigestImpl implements TaskDigest {

    private static final Logger log = LoggerFactory.getLogger(TaskDigestImpl.class);

    /**
     * 最多列多少条进行中的任务。
     *
     * <p>超过这个数说明队列有问题，而不是提示词该更长 ——
     * 列 20 条会让模型把注意力花在念清单上，反而答不好"那条怎么样了"。
     */
    private static final int MAX_ACTIVE = 8;

    /** 最近结束的任务列几条。5 条覆盖"刚才那个"这个高频问法。 */
    private static final int MAX_RECENT = 5;

    /** 需求原文截断长度。任务标题已经概括过一次，这里留够用来说清"是哪件事"。 */
    private static final int REQUIREMENT_MAX = 80;

    /** 结果/失败原因的截断长度。比需求短：只要够看出是哪一类。 */
    private static final int DETAIL_MAX = 100;

    private final HubTaskMapper taskMapper;
    private final HubProjectMapper projectMapper;

    public TaskDigestImpl(HubTaskMapper taskMapper, HubProjectMapper projectMapper) {
        this.taskMapper = taskMapper;
        this.projectMapper = projectMapper;
    }

    @Override
    public String digest(Long userId) {
        List<HubTask> all;
        try {
            all = load(userId);
        } catch (RuntimeException e) {
            log.warn("读取任务清单失败，本次提示词不带任务列表：{}", e.getMessage());
            return "";
        }
        if (all.isEmpty()) {
            return "";
        }

        List<HubTask> active = new ArrayList<>();
        List<HubTask> finished = new ArrayList<>();
        for (HubTask t : all) {
            if (TaskStatus.terminal(t.getStatus())) {
                finished.add(t);
            } else {
                active.add(t);
            }
        }

        Map<Long, String> projectNames = projectNames(all);

        StringBuilder sb = new StringBuilder();
        if (!active.isEmpty()) {
            sb.append("【正在跑的任务】\n");
            sb.append("这些任务还没结束。用户问「那个怎么样了」「改完了吗」时，");
            sb.append("先去这里找对应的编号，用真实状态回答，不要凭印象说。\n");
            int shown = 0;
            for (HubTask t : active) {
                if (shown >= MAX_ACTIVE) {
                    break;
                }
                sb.append("- ").append(taskNo(t))
                        .append("【").append(TaskStatus.label(TaskStatus.normalize(t.getStatus()))).append("】")
                        .append(reqOf(t)).append("\n");
                sb.append("  项目：").append(projectText(t, projectNames))
                        .append("｜开始：").append(agoText(t.getStartedAt() != null ? t.getStartedAt() : t.getCreatedAt()))
                        .append("\n");
                shown++;
            }
            if (active.size() > shown) {
                sb.append("- 另有 ").append(active.size() - shown).append(" 个进行中的任务未列出\n");
            }
        }

        if (!finished.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append("【最近结束的任务】\n");
            sb.append("用户问「刚才那个成了吗」时，这里是答案。");
            sb.append("注意区分「成功」「失败」「已取消」—— 取消是用户自己喊停的，不是出错。\n");
            int shown = 0;
            for (HubTask t : finished) {
                if (shown >= MAX_RECENT) {
                    break;
                }
                sb.append("- ").append(taskNo(t))
                        .append("【").append(TaskStatus.label(TaskStatus.normalize(t.getStatus()))).append("】")
                        .append(reqOf(t)).append("\n");
                String why = failureOf(t);
                if (!why.isEmpty()) {
                    // 失败原因单独一行：它常是用户追问的第一句
                    sb.append("  原因：").append(why).append("\n");
                }
                String ok = summaryOf(t);
                if (!ok.isEmpty()) {
                    sb.append("  结果：").append(ok).append("\n");
                }
                sb.append("  项目：").append(projectText(t, projectNames))
                        .append("｜结束：").append(agoText(t.getFinishedAt()))
                        .append("\n");
                shown++;
            }
            if (finished.size() > shown) {
                sb.append("- 另有 ").append(finished.size() - shown)
                        .append(" 个已结束的任务未列出（在任务中心可查全部历史）\n");
            }
        }
        return sb.toString();
    }

    /**
     * 读任务：最近一批 + 所有未结束的。
     *
     * <p>为什么两批要合并：{@code selectRecent} 只有一个 limit。
     * 一个跑了三天的长任务不在"最近 N 条"里，但它恰恰是用户最想知道的
     * 那一条（"它怎么还没完"）。所以补取 {@code selectInFlight} 并前插。
     *
     * <p>按 userId 裁剪时，在飞任务也要过一遍：{@code selectInFlight}
     * 没有用户维度，直接并进去会把别人的任务塞给成员。
     */
    private List<HubTask> load(Long userId) {
        int fetch = (MAX_ACTIVE + MAX_RECENT) * 4;
        List<HubTask> out = new ArrayList<>(select(userId, fetch));

        List<HubTask> inFlight;
        try {
            inFlight = taskMapper.selectInFlight();
        } catch (RuntimeException e) {
            // 桩件或老库可能没有这个方法，退化成只用 recent
            log.debug("读取进行中任务失败，仅用最近任务：{}", e.getMessage());
            return out;
        }
        if (inFlight == null || inFlight.isEmpty()) {
            return out;
        }
        Set<Long> seen = new HashSet<>();
        for (HubTask t : out) {
            if (t.getId() != null) {
                seen.add(t.getId());
            }
        }
        List<HubTask> extra = new ArrayList<>();
        for (HubTask t : inFlight) {
            if (t.getId() == null || !seen.add(t.getId())) {
                continue;
            }
            // user_id 为 null 的历史任务对所有人可见 —— 与任务中心的口径一致，
            // 不在这里另立一套更严的规则，否则会出现"页面看得到、提示词看不到"。
            if (userId != null && t.getUserId() != null && !userId.equals(t.getUserId())) {
                continue;
            }
            extra.add(t);
        }
        // 前插：进行中的排在最近结束的之前，与下面的分段顺序一致
        out.addAll(0, extra);
        return out;
    }

    private List<HubTask> select(Long userId, int limit) {
        List<HubTask> l = userId == null
                ? taskMapper.selectRecent(limit)
                : taskMapper.selectRecentForUser(userId, limit);
        return l == null ? List.of() : l;
    }

    /**
     * 项目 id → 名字。
     *
     * <p>提示词里写 {@code 项目：#3} 对模型没有意义，它没法把 3 和"明景 PMS"
     * 对上；而用户说的是项目名。这里一次性把用到的项目查出来，
     * 不在循环里逐条查（一次对话拼一次提示词，N 条任务就是 N 次往返）。
     */
    private Map<Long, String> projectNames(List<HubTask> tasks) {
        Set<Long> ids = new HashSet<>();
        for (HubTask t : tasks) {
            if (t.getProjectId() != null) {
                ids.add(t.getProjectId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> out = new HashMap<>();
        try {
            List<HubProject> ps = projectMapper.selectAll();
            if (ps != null) {
                for (HubProject p : ps) {
                    if (p.getId() != null && ids.contains(p.getId())) {
                        String name = p.getName();
                        out.put(p.getId(), name == null || name.isBlank() ? p.getProjectNo() : name);
                    }
                }
            }
        } catch (RuntimeException e) {
            // 查不到就退回编号，这条不完美但不该让整段清单消失
            log.debug("按 id 取名失败，任务清单里用项目编号代替：{}", e.getMessage());
        }
        return out;
    }

    private static String taskNo(HubTask t) {
        String no = t.getTaskNo();
        return no == null || no.isBlank() ? "（无编号）" : no;
    }

    private static String reqOf(HubTask t) {
        String s = t.getTitle();
        if (s == null || s.isBlank()) {
            s = t.getRawRequirement();
        }
        if (s == null || s.isBlank()) {
            return "（没写需求）";
        }
        return abbreviate(s, REQUIREMENT_MAX);
    }

    private static String projectText(HubTask t, Map<Long, String> names) {
        if (t.getProjectId() == null) {
            return "未指定";
        }
        String n = names.get(t.getProjectId());
        return n == null ? "项目 #" + t.getProjectId() : n;
    }

    private static String failureOf(HubTask t) {
        if (!TaskStatus.FAILED.equals(TaskStatus.normalize(t.getStatus()))) {
            return "";
        }
        String e = t.getErrorMessage();
        return e == null || e.isBlank() ? "" : abbreviate(e, DETAIL_MAX);
    }

    private static String summaryOf(HubTask t) {
        if (!TaskStatus.SUCCESS.equals(TaskStatus.normalize(t.getStatus()))) {
            return "";
        }
        String s = t.getResultSummary();
        if (s == null || s.isBlank()) {
            s = t.getDiffStat();
        }
        return s == null || s.isBlank() ? "" : abbreviate(s, DETAIL_MAX);
    }

    /**
     * 把绝对时间说成"多久以前"。
     *
     * <p>模型对"3 小时前"的理解比"2026-12-04 09:15:33"可靠得多 ——
     * 后者它会拿去和当前时间做减法，而它对"现在几点"没有可靠认知。
     * 这也是为什么这一节不写绝对时间戳。
     */
    private static String agoText(LocalDateTime t) {
        if (t == null) {
            return "未知";
        }
        long m = Duration.between(t, LocalDateTime.now()).toMinutes();
        if (m < 1) {
            // 负数也走这里（时钟回拨或库里时间在未来），不编一个离谱的数字
            return "刚刚";
        }
        if (m < 60) {
            return m + " 分钟前";
        }
        long h = m / 60;
        return h < 24 ? h + " 小时前" : (h / 24) + " 天前";
    }

    private static String abbreviate(String s, int max) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
