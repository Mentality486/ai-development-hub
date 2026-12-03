package com.aihub.project.service;

import com.aihub.common.ProjectDigest;
import com.aihub.project.entity.HubProject;
import com.aihub.project.mapper.HubProjectMapper;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 项目清单的提示词实现。
 *
 * <p>这段文本会被拼进小明的 system prompt，所以每一行都在解决一个具体问题：
 * <ul>
 *   <li><b>写路径</b>：用户说"改一下登录"，小明要能说出"/home/wangchong/projects/mgiot-pms"，
 *       而不是只知道一个名字。名字对不上目录时，任务会开错仓库。</li>
 *   <li><b>写类型</b>：JAVA_MAVEN / NODE 决定验收时跑 mvn 还是 npm，
 *       小明在派活前就该知道自己面对的是哪种项目。</li>
 *   <li><b>不列归档项目</b>：ARCHIVED 的项目还留在表里是为了留痕，
 *       列进提示词会让小明拿它去接活。</li>
 *   <li><b>按人裁剪</b>：成员只看到自己负责的与公共项目。
 *       需求原话是「每个成员负责的项目不同」—— 全量清单会让成员的小明
 *       以为自己也能改别人的仓库。</li>
 * </ul>
 *
 * <p><b>为什么查库失败时返回空串而不是抛异常</b>：这段文本是增强项。
 * 项目表读不到（比如迁移还没跑完）不该让整个对话不可用 ——
 * 没有项目清单，小明退化成"不知道有哪些项目"，但至少还能正常聊天。
 */
@Component
public class ProjectDigestImpl implements ProjectDigest {

    private static final Logger log = LoggerFactory.getLogger(ProjectDigestImpl.class);

    /**
     * 最多列多少个项目。
     *
     * <p>项目多起来以后，全量列进 system prompt 会挤占上下文，而且大部分项目
     * 跟当轮对话无关。20 个足够覆盖真实团队的规模；超出的提示"还有更多"，
     * 而不是让模型以为只有这些。
     */
    private static final int MAX_LISTED = 20;

    private final HubProjectMapper projectMapper;

    public ProjectDigestImpl(HubProjectMapper projectMapper) {
        this.projectMapper = projectMapper;
    }

    /** 全量清单。只在不知道"问的是谁"时使用，见 {@link #digest(Long)}。 */
    @Override
    public String digest() {
        return render(loadAll());
    }

    @Override
    public String digest(Long userId) {
        return render(loadForUser(userId));
    }

    @Override
    public List<ProjectBrief> activeProjects() {
        return briefs(loadAll());
    }

    @Override
    public List<ProjectBrief> activeProjects(Long userId) {
        return briefs(loadForUser(userId));
    }

    /**
     * 取当前用户能看的项目。
     *
     * <p>userId 为 null 时退回"全量"而不是"只有公共项目"：这条路径上是
     * {@code /v1} 共享口令的调用，它代表的是整个中枢自己，不是某个具体成员。
     * 真按"公共项目"裁剪会让这条链路突然看不到任何项目 —— 表现为
     * 微信那边一切正常、走 /v1 就什么都不会干，这种差异极难排查。
     */
    private List<HubProject> loadForUser(Long userId) {
        if (userId == null) {
            return loadAll();
        }
        try {
            return projectMapper.selectActiveForUser(userId);
        } catch (RuntimeException e) {
            log.warn("读取用户 {} 的项目清单失败，本次提示词不带项目列表：{}", userId, e.getMessage());
            return List.of();
        }
    }

    private List<HubProject> loadAll() {
        try {
            List<HubProject> list = projectMapper.selectActive();
            return list == null ? List.of() : list;
        } catch (RuntimeException e) {
            log.warn("读取项目清单失败，本次提示词不带项目列表：{}", e.getMessage());
            return List.of();
        }
    }

    private static List<ProjectBrief> briefs(List<HubProject> projects) {
        return projects.stream()
                .map(p -> new ProjectBrief(p.getId(), p.getProjectNo(), p.getName(),
                        p.getProjectType(), p.getLocalPath(), p.getTechStack()))
                .toList();
    }

    private static String render(List<HubProject> projects) {
        if (projects.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (HubProject p : projects) {
            if (shown >= MAX_LISTED) {
                break;
            }
            sb.append("- ").append(safe(p.getName(), p.getProjectNo()));
            if (p.getProjectNo() != null && !p.getProjectNo().isBlank()) {
                sb.append("（编号 ").append(p.getProjectNo()).append("）");
            }
            sb.append("\n  路径：").append(safe(p.getLocalPath(), "未设置"));
            if (p.getProjectType() != null && !p.getProjectType().isBlank()) {
                sb.append("\n  类型：").append(p.getProjectType());
            }
            if (p.getTechStack() != null && !p.getTechStack().isBlank()) {
                sb.append("\n  技术栈：").append(p.getTechStack());
            }
            if (p.getDescription() != null && !p.getDescription().isBlank()) {
                sb.append("\n  说明：").append(abbreviate(p.getDescription(), 120));
            }
            sb.append("\n");
            shown++;
        }
        if (projects.size() > shown) {
            sb.append("- 另有 ").append(projects.size() - shown)
                    .append(" 个项目未列出（数量太多，按需在项目中心查看）\n");
        }
        return sb.toString();
    }

    private static String safe(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "未命名" : b);
    }

    private static String abbreviate(String s, int max) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
