package com.aihub.memory.service;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.SettingKeys;
import com.aihub.common.SettingReader;
import com.aihub.memory.entity.Memory;
import com.aihub.memory.mapper.MemoryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆中心。
 *
 * <p>两类用途：
 * <ol>
 *   <li><b>注入</b> —— {@link #recall} 把相关记忆拼成一段文本给系统提示词用</li>
 *   <li><b>管理</b> —— 增删改查、归档、导出 Markdown，供人在后台 review</li>
 * </ol>
 *
 * <p><b>为什么注入要分预算而不是全塞</b>：记忆只增不减，全量注入会撑爆上下文，
 * 而且大部分与当前任务无关。这里按层分配条数（系统 > 用户 > 项目 > Agent），
 * 每层内部按重要度取。这样总量可控，且"越共通的记忆越优先"。
 */
@Service
public class MemoryService {

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);

    /**
     * 每层注入的条数上限默认值。
     *
     * <p>下面三个数都可以在「系统配置」页调（{@code memory.recall.*}）。
     * 常量保留作兜底：设置表没建、迁移没跑、或者有人把行删了，
     * 注入仍按老值工作，而不是一条记忆都不给。
     */
    private static final int PER_SCOPE_LIMIT = 8;

    /** 单条记忆注入时的截断长度 —— 有人会把整篇文档贴进 content。 */
    private static final int PER_ITEM_CHARS = 500;

    /** 注入文本总长度上限，超出就截断并注明。 */
    private static final int TOTAL_CHARS = 3000;

    private final MemoryMapper mapper;

    private final ObjectProvider<SettingReader> settingReaderProvider;

    public MemoryService(MemoryMapper mapper) {
        this(mapper, null);
    }

    /**
     * @param settingReaderProvider 可空。单测直接 new 时不传，走常量兜底。
     *
     * <p><b>这个 {@code @Autowired} 不能省</b>：类里有两个构造器时，Spring 不知道
     * 该用哪个，会直接报 {@code No default constructor found} 让整个应用起不来。
     * 加在"参数更全"的那个上，容器才会注入 ObjectProvider 而不是挑单参那个。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public MemoryService(MemoryMapper mapper,
                         ObjectProvider<SettingReader> settingReaderProvider) {
        this.mapper = mapper;
        this.settingReaderProvider = settingReaderProvider;
    }

    private SettingReader settings() {
        if (settingReaderProvider == null) {
            return SettingReader.NONE;
        }
        SettingReader r = settingReaderProvider.getIfAvailable();
        return r == null ? SettingReader.NONE : r;
    }

    /**
     * 三个召回参数每次现读。
     *
     * <p>不缓存到字段：这三个值决定"AI 这次能看到多少记忆"，用户在配置页调完之后
     * 发下一条消息就该按新值来。缓存到字段意味着要重启后端，而重启是有感的 ——
     * 用户多半会以为"改了没用"。
     */
    private int perScopeLimit() {
        return Math.max(1, settings().intValue(SettingKeys.MEMORY_PER_SCOPE, PER_SCOPE_LIMIT));
    }

    private int perItemChars() {
        return Math.max(1, settings().intValue(SettingKeys.MEMORY_ITEM_CHARS, PER_ITEM_CHARS));
    }

    private int totalChars() {
        return Math.max(1, settings().intValue(SettingKeys.MEMORY_TOTAL_CHARS, TOTAL_CHARS));
    }

    // ------------------------------------------------------------------ 注入

    /**
     * 召回并拼装记忆文本，供系统提示词使用。
     *
     * @param userKey   当前用户标识（可空）。<b>用系统账号的登录名</b>，网页端与微信端一致
     * @param projectId 当前项目 id（可空）
     * @param agentKey  当前 Agent key（可空）
     * @return 拼好的文本；没有任何记忆时返回空串（调用方据此决定不加这一段）
     * @see #create(Memory, String) 关于 userKey 只允许一种写法的说明
     */
    public String recall(String userKey, Long projectId, String agentKey) {
        List<Memory> picked = new ArrayList<>();
        int perScope = perScopeLimit();

        // 顺序即优先级：系统层最通用，排最前；任务层太具体，不参与通用召回
        picked.addAll(safe(() -> mapper.selectActive(Memory.SCOPE_SYSTEM, Memory.GLOBAL_KEY, perScope)));
        picked.addAll(safe(() -> mapper.selectGeneric(Memory.SCOPE_SYSTEM, perScope)));

        if (userKey != null && !userKey.isBlank()) {
            picked.addAll(safe(() -> mapper.selectActive(Memory.SCOPE_USER, userKey, perScope)));
        }
        // 注意这一行：scope_key = '' 的 USER 记忆会注入<b>所有人</b>。
        // 它不是 bug，是"想问全团队都该知道的事"这个用途；但也正因为如此，
        // create() 里不允许 USER 层留空 —— 留空等于不小心把它变成全员可见。
        picked.addAll(safe(() -> mapper.selectGeneric(Memory.SCOPE_USER, perScope)));

        if (projectId != null) {
            picked.addAll(safe(() -> mapper.selectActive(Memory.SCOPE_PROJECT, String.valueOf(projectId), perScope)));
        }
        picked.addAll(safe(() -> mapper.selectGeneric(Memory.SCOPE_PROJECT, perScope)));

        if (agentKey != null && !agentKey.isBlank()) {
            picked.addAll(safe(() -> mapper.selectActive(Memory.SCOPE_AGENT, agentKey, perScope)));
        }

        if (picked.isEmpty()) {
            return "";
        }

        // 同一 id 可能被 selectActive 和 selectGeneric 各取一次（scope_key 为空串时不会，
        // 但防御性地去重，避免 prompt 里出现两条一模一样的记忆）
        Map<Long, Memory> uniq = new LinkedHashMap<>();
        for (Memory m : picked) {
            uniq.putIfAbsent(m.getId(), m);
        }
        List<Memory> list = new ArrayList<>(uniq.values());

        int budget = totalChars();
        StringBuilder sb = new StringBuilder();
        List<Long> hitIds = new ArrayList<>();
        for (Memory m : list) {
            String line = "- " + m.getTitle() + "：" + shrink(m.getContent());
            if (sb.length() + line.length() > budget) {
                sb.append("- （还有 ").append(list.size() - hitIds.size())
                        .append(" 条记忆因篇幅未列出，可在「记忆」页查看）\n");
                break;
            }
            sb.append(line).append('\n');
            hitIds.add(m.getId());
        }

        // 记录命中：这是"这条记忆到底有用吗"的唯一依据
        if (!hitIds.isEmpty()) {
            try {
                mapper.markHits(hitIds);
            } catch (Exception e) {
                // 计数失败不该影响对话本身 —— 记忆注入是增强，不是主流程
                log.warn("记忆命中计数失败：{}", e.getMessage());
            }
        }
        return sb.toString();
    }

    /** 单条过长时截断并注明，让人知道原文还有更多。 */
    private String shrink(String content) {
        if (content == null) {
            return "";
        }
        int limit = perItemChars();
        String oneLine = content.replace('\n', ' ').trim();
        if (oneLine.length() <= limit) {
            return oneLine;
        }
        return oneLine.substring(0, limit) + "…（原文更长）";
    }

    /** 某一层查询失败不该让整个对话挂掉。 */
    private List<Memory> safe(java.util.function.Supplier<List<Memory>> q) {
        try {
            return q.get();
        } catch (Exception e) {
            log.warn("查询记忆失败，已跳过该层：{}", e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------ 管理

    public List<Memory> page(String scope, String scopeKey, String status, String keyword, int page, int size) {
        int p = Math.max(1, page);
        int s = Math.min(Math.max(1, size), 200);
        return mapper.selectPage(blankToNull(scope), blankToNull(scopeKey), blankToNull(status),
                blankToNull(keyword), (p - 1) * s, s);
    }

    public long count(String scope, String scopeKey, String status, String keyword) {
        return mapper.countPage(blankToNull(scope), blankToNull(scopeKey), blankToNull(status),
                blankToNull(keyword));
    }

    public Memory get(Long id) {
        Memory m = mapper.selectById(id);
        if (m == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "记忆不存在");
        }
        return m;
    }

    /**
     * 新建记忆。
     *
     * <p>{@code MemoryGuard.assertClean} 在写库之前 —— 校验放在这里而不是前端，
     * 是因为接口也能被直接调（微信侧、脚本侧），前端的校验挡不住它们。
     *
     * <p><b>为什么 USER 层不允许留空归属键</b>：{@code scope_key = ''} 的 USER 记忆
     * 会被 {@link #recall} 里的 {@code selectGeneric(USER)} 注入到<b>每一个人</b>的
     * 系统提示词里。页面上的表单默认就是空串，人填完标题内容顺手点保存，
     * 一条「我讨厌啰嗦」就变成了对所有同事生效的规矩 —— 而且没有任何地方能看出
     * 它其实是"谁的"记忆，出了问题也无从追溯。要表达"全团队都适用"请用系统层，
     * 那里语义明确、页面上也标着「所有人」。
     *
     * <p><b>归属键只允许一种写法</b>：统一用系统账号的登录名（如 {@code admin}）。
     * 曾经网页端写登录名、微信端写 {@code xxx@im.wechat}，同一个人在两个入口
     * 各记一份、互不可见 —— 网页上说过的偏好在微信里一律不认，且不报错。
     */
    @Transactional
    public Memory create(Memory m, String operator) {
        validate(m);
        MemoryGuard.assertClean(m.getTitle(), m.getContent());

        m.setId(null);
        m.setScope(normalizeScope(m.getScope()));
        m.setScopeKey(m.getScopeKey() == null ? "" : m.getScopeKey().trim());
        if (Memory.SCOPE_USER.equals(m.getScope()) && m.getScopeKey().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "用户记忆要指明是谁的：填登录名（如 admin）。"
                            + "想让所有人都看到，请把层级改成「系统」");
        }
        m.setSource(m.getSource() == null ? Memory.SOURCE_MANUAL : m.getSource());
        m.setImportance(clampImportance(m.getImportance()));
        m.setStatus(m.getStatus() == null ? Memory.STATUS_ACTIVE : m.getStatus());
        m.setHitCount(0);
        m.setCreatedBy(operator);
        mapper.insert(m);
        log.info("新增记忆 #{} [{}:{}] {}", m.getId(), m.getScope(), m.getScopeKey(), m.getTitle());
        return m;
    }

    /**
     * 按标题覆盖写：同一层、同一归属键、同一标题只保留一条，内容永远是最新那次。
     *
     * <p><b>为什么需要它</b>：系统自己产出的记忆（任务复盘、Agent 战绩、项目最近交付、
     * 中枢运行概况）如果每次都追加一条，跑几百个任务之后就会把召回窗口占满 ——
     * 每层只取 {@code memory.recall.per-scope} 条（默认 8），用户自己的偏好会被
     * 系统流水挤出去，而且列表页会变成一屏又一屏"任务复盘"。
     *
     * <p>固定标题 + 覆盖写保证每种摘要恒为一条。用户仍然可以在「记忆」页改它或删它 ——
     * 删了下次任务会重新建一条，这正是期望行为。
     *
     * @return 落库后的记忆；内容为空或写库失败时返回 null
     */
    @Transactional
    public Memory upsertByTitle(Memory m, String operator) {
        if (m == null || m.getTitle() == null || m.getTitle().isBlank()) {
            return null;
        }
        m.setId(null);
        m.setScope(normalizeScope(m.getScope()));
        m.setScopeKey(m.getScopeKey() == null ? "" : m.getScopeKey().trim());
        if (Memory.SCOPE_USER.equals(m.getScope()) && m.getScopeKey().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "用户记忆要指明是谁的：填登录名（如 admin）。");
        }
        Memory old = mapper.selectByTitle(m.getScope(), m.getScopeKey(), m.getTitle());
        if (old == null) {
            return create(m, operator);
        }
        old.setContent(m.getContent());
        if (m.getSource() != null) {
            old.setSource(m.getSource());
        }
        if (m.getImportance() != null) {
            old.setImportance(clampImportance(m.getImportance()));
        }
        old.setTags(m.getTags());
        old.setStatus(Memory.STATUS_ACTIVE);
        return update(old.getId(), old, operator);
    }

    @Transactional
    public Memory update(Long id, Memory patch, String operator) {
        Memory old = get(id);
        // 只覆盖显式给了的字段：null 代表"这次不打算改这个字段"，
        // 直接整体覆盖会把没传的字段清空
        if (patch.getTitle() != null) {
            old.setTitle(patch.getTitle());
        }
        if (patch.getContent() != null) {
            old.setContent(patch.getContent());
        }
        if (patch.getTags() != null) {
            old.setTags(patch.getTags());
        }
        if (patch.getImportance() != null) {
            old.setImportance(clampImportance(patch.getImportance()));
        }
        if (patch.getStatus() != null) {
            old.setStatus(patch.getStatus());
        }
        if (patch.getScopeKey() != null) {
            old.setScopeKey(patch.getScopeKey().trim());
        }
        validate(old);
        // 修改也要过一遍：可以绕过新增校验的话，那层拦截等于没有
        MemoryGuard.assertClean(old.getTitle(), old.getContent());

        mapper.updateById(old);
        log.info("修改记忆 #{}（操作人 {}）", id, operator);
        return old;
    }

    /** 归档。不物理删除 —— 记忆是经验，删了就找不回来了。 */
    @Transactional
    public void archive(Long id, String operator) {
        Memory m = get(id);
        m.setStatus(Memory.STATUS_ARCHIVED);
        mapper.updateById(m);
        log.info("归档记忆 #{}（操作人 {}）", id, operator);
    }

    /** 恢复。 */
    @Transactional
    public void restore(Long id, String operator) {
        Memory m = get(id);
        m.setStatus(Memory.STATUS_ACTIVE);
        mapper.updateById(m);
        log.info("恢复记忆 #{}（操作人 {}）", id, operator);
    }

    /**
     * 物理删除。
     *
     * <p>只在"确实要抹掉"时用（比如误把敏感信息写了进去 —— 归档还留着原文）。
     * 界面上默认给的是「归档」，删除要额外确认。
     */
    @Transactional
    public void delete(Long id, String operator) {
        get(id);
        mapper.deleteById(id);
        log.warn("物理删除记忆 #{}（操作人 {}）—— 此操作不可恢复", id, operator);
    }

    /** 各层条数，给页面上的分布用。 */
    public Map<String, Long> distribution() {
        Map<String, Long> m = new LinkedHashMap<>();
        // 固定顺序，前端不用自己排
        for (String s : List.of(Memory.SCOPE_SYSTEM, Memory.SCOPE_USER, Memory.SCOPE_PROJECT,
                Memory.SCOPE_AGENT, Memory.SCOPE_TASK)) {
            m.put(s, 0L);
        }
        try {
            for (Map<String, Object> row : mapper.countByScope()) {
                Object k = row.get("k");
                Object v = row.get("v");
                if (k != null) {
                    m.put(String.valueOf(k), v == null ? 0L : ((Number) v).longValue());
                }
            }
        } catch (Exception e) {
            log.warn("统计记忆分布失败：{}", e.getMessage());
        }
        return m;
    }

    /**
     * 导出为 Markdown，供人 review 与存档。
     *
     * <p>需求要求"Markdown + MySQL"，这里的定位是：DB 是唯一真源，
     * Markdown 是只读镜像。反过来的话要自己实现并发写与索引，等于重造数据库。
     */
    public String exportMarkdown() {
        List<Memory> all = mapper.selectPage(null, null, Memory.STATUS_ACTIVE, null, 0, 2000);
        StringBuilder sb = new StringBuilder();
        // 导出文件会被多人共用（一人一个 AI 之后这里不再只属于某一个人），
        // 标题不带具体名字，否则别人的导出里会写着一个人的助手名。
        sb.append("# 工作记忆\n\n");
        sb.append("> 由系统从数据库导出，请勿手工修改本文件后再导入 ——");
        sb.append("页面上的修改是唯一入口。\n\n");

        Map<String, List<Memory>> byScope = new LinkedHashMap<>();
        for (Memory m : all) {
            byScope.computeIfAbsent(m.getScope(), k -> new ArrayList<>()).add(m);
        }
        String[] titles = {"SYSTEM", "USER", "PROJECT", "AGENT", "TASK"};
        String[] heads = {"系统记忆", "用户记忆", "项目记忆", "Agent 记忆", "任务记忆"};
        for (int i = 0; i < titles.length; i++) {
            List<Memory> list = byScope.get(titles[i]);
            if (list == null || list.isEmpty()) {
                continue;
            }
            sb.append("## ").append(heads[i]).append("\n\n");
            for (Memory m : list) {
                sb.append("### ").append(m.getTitle());
                if (m.getImportance() != null) {
                    sb.append("  `重要度 ").append(m.getImportance()).append("`");
                }
                sb.append("\n\n").append(m.getContent()).append("\n\n");
                if (m.getTags() != null && !m.getTags().isBlank()) {
                    sb.append("标签：").append(m.getTags()).append("\n\n");
                }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 校验

    private void validate(Memory m) {
        if (m.getScope() == null || m.getScope().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "必须指定记忆层级（scope）");
        }
        if (m.getTitle() == null || m.getTitle().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "记忆必须有标题");
        }
        if (m.getTitle().length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "标题不能超过 200 字");
        }
        if (m.getContent() == null || m.getContent().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "记忆内容不能为空");
        }
        // SYSTEM 层的归属键必须是 global —— 允许别的值会让系统层被拆散，
        // 而注入时只查 global，那些记忆就永远不会生效
        if (Memory.SCOPE_SYSTEM.equals(m.getScope())
                && m.getScopeKey() != null && !m.getScopeKey().isBlank()
                && !Memory.GLOBAL_KEY.equals(m.getScopeKey())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "系统层记忆的归属键只能是 global");
        }
    }

    private String normalizeScope(String scope) {
        String s = scope == null ? "" : scope.trim().toUpperCase();
        return switch (s) {
            case Memory.SCOPE_USER, Memory.SCOPE_PROJECT, Memory.SCOPE_AGENT,
                 Memory.SCOPE_TASK, Memory.SCOPE_SYSTEM -> s;
            default -> throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "未知的记忆层级：" + scope + "（可选 USER / PROJECT / AGENT / TASK / SYSTEM）");
        };
    }

    private int clampImportance(Integer v) {
        if (v == null) {
            return 3;
        }
        return Math.min(5, Math.max(1, v));
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
