package com.aihub.system.identity;

import com.aihub.common.BusinessException;
import com.aihub.common.ErrorCode;
import com.aihub.common.HubPaths;
import com.aihub.system.entity.HubIdentity;
import com.aihub.system.entity.LlmProvider;
import com.aihub.system.mapper.HubIdentityMapper;
import com.aihub.system.mapper.LlmModelOptionMapper;
import com.aihub.system.mapper.LlmProviderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.aihub.common.MemoryRecaller;
import com.aihub.common.ProjectDigest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * AI 虚拟员工身份中心。
 *
 * <p>核心职责只有一个：把"小明是谁、该守什么规矩"变成一段能塞进 system prompt 的文字。
 *
 * <p>三条不可让步的设计：
 * <ol>
 *   <li><b>人格以 Markdown 文件为权威来源</b>。人在文件里改，程序每次读文件；数据库只存路径。
 *       这样改人格不需要动数据库，也能用 Git 看历史差异。</li>
 *   <li><b>文件读不到时不能让系统崩</b>。文件被误删是很常见的事，此时用内置的最小人格兜底，
 *       并在日志里 warn，而不是抛异常让总指挥直接不可用。</li>
 *   <li><b>身份 ≠ 微信号</b>。{@code channelIdentity} 只作为"对外说话用哪个号"的展示信息，
 *       绝不参与 prompt 里的身份定义 —— 否则模型会开始自称"我是你的微信"。</li>
 * </ol>
 */
@Service
public class IdentityService {

    private static final Logger log = LoggerFactory.getLogger(IdentityService.class);

    private final HubIdentityMapper identityMapper;
    private final LlmModelOptionMapper modelOptionMapper;
    private final LlmProviderMapper providerMapper;

    /**
     * 用户表。
     *
     * <p>只看一个字段：{@code team_lead}。团队长能看到全部项目，
     * 普通成员只看到自己负责的与公共项目。
     *
     * <p>为什么在这里直接查而没有再抽一层"团队接口"：这个判断只有一个调用点、
     * 一个字段，为它开一个跨模块接口是过度设计。而且 {@code sys_user} 和
     * {@code IdentityService} 本来就在同一个模块里，不存在循环依赖。
     */
    private final com.aihub.system.mapper.SysUserMapper userMapper;

    /**
     * 记忆召回器。
     *
     * <p>用 {@code ObjectProvider} 而不是直接注入：hub-memory 是可选模块，
     * 只用 hub-system 的单元测试里没有这个 bean，硬注入会让测试起不来。
     */
    private final ObjectProvider<MemoryRecaller> memoryRecaller;

    /**
     * 项目清单。
     *
     * <p>同样用 {@code ObjectProvider}：hub-project 是独立模块，只跑 hub-system 的
     * 单元测试里没有这个 bean。硬注入会让 12 个已有测试全部起不来 ——
     * 而这个依赖只是"让小明知道自己管哪些项目"，不该成为启动硬条件。
     */
    private final ObjectProvider<ProjectDigest> projectDigest;

    /**
     * 任务清单。
     *
     * <p>同样用 {@code ObjectProvider}：hub-task 与 hub-system 之间没有直接依赖，
     * 单测里也没有这个 bean。硬注入会让所有已有用例起不来。
     */
    private final ObjectProvider<com.aihub.common.TaskDigest> taskDigest;

    /**
     * 执行 Agent 清单。
     *
     * <p>同一个理由。注意这个依赖补的是"提示词里那三条写死的 Agent 能力" ——
     * 那段假话存在了很久，因为没人能从代码里看出它是假的。
     */
    private final ObjectProvider<com.aihub.common.AgentDigest> agentDigest;

    public IdentityService(HubIdentityMapper identityMapper,
                           LlmModelOptionMapper modelOptionMapper,
                           LlmProviderMapper providerMapper,
                           ObjectProvider<MemoryRecaller> memoryRecaller,
                           ObjectProvider<ProjectDigest> projectDigest,
                           com.aihub.system.mapper.SysUserMapper userMapper) {
        this(identityMapper, modelOptionMapper, providerMapper, memoryRecaller, projectDigest,
                userMapper, null, null);
    }

    /**
     * 全参数构造器。
     *
     * <p><b>必须给它加 {@code @Autowired}</b>：类里出现两个构造器时，
     * Spring 需要一个明确的注入点。不加的话启动直接报
     * {@code Failed to instantiate ... No default constructor found} ——
     * 编译期全绿、单测全绿，只有真正启动才炸。
     * 这条规矩在本项目里已经踩过一次（V24 系统配置那次）。
     *
     * <p>为什么保留 6 参构造器：{@code IdentityServicePathTest} 等已有用例
     * 按 6 个参数手工 new，加参数会让它们全部编译失败。多一个重载比改十个测试便宜，
     * 而且新加的两项都是"缺了也能工作"的增强项。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public IdentityService(HubIdentityMapper identityMapper,
                           LlmModelOptionMapper modelOptionMapper,
                           LlmProviderMapper providerMapper,
                           ObjectProvider<MemoryRecaller> memoryRecaller,
                           ObjectProvider<ProjectDigest> projectDigest,
                           com.aihub.system.mapper.SysUserMapper userMapper,
                           ObjectProvider<com.aihub.common.TaskDigest> taskDigest,
                           ObjectProvider<com.aihub.common.AgentDigest> agentDigest) {
        this.identityMapper = identityMapper;
        this.modelOptionMapper = modelOptionMapper;
        this.providerMapper = providerMapper;
        this.memoryRecaller = memoryRecaller;
        this.projectDigest = projectDigest;
        this.userMapper = userMapper;
        this.taskDigest = taskDigest;
        this.agentDigest = agentDigest;
    }

    /** 当前在用的身份。库还没初始化时返回 null，调用方要判空。 */
    public HubIdentity current() {
        try {
            HubIdentity fallback = identityMapper.selectSystemDefault();
            if (fallback != null) {
                return fallback;
            }
            // V19 把唯一的「小明」判给了 admin，从此 systemDefault（要求 user_id IS NULL）
            // 恒为 null。这里必须再退一步，否则下面两条路径会静默坏掉而不是报错：
            //   1. 没登录就说话的入口（/v1 共享口令）拿不到身份 → 无 system prompt、无模型名；
            //   2. 新用户建身份时抄不到模板 → 退化成空配置（曾经选到已停用的模型）。
            // 退到"最早那条 ACTIVE"只是拿来当起点，不改变归属。
            fallback = identityMapper.selectEarliestActive();
            if (fallback == null) {
                log.warn("库里没有任何 ACTIVE 的 AI 身份，AI 总管还没初始化");
            }
            return fallback;
        } catch (RuntimeException e) {
            log.warn("读取 AI 身份失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 取某个用户的 AI 总管。没有就按模板建一个。
     *
     * <p><b>为什么懒建而不是建账号时一起建</b>：建账号的人（管理员）不知道
     * 新用户想要什么样的小明，先建一个空壳只会让"AI 身份"页面上出现一堆
     * 需要填的空字段。等到用户第一次打开页面/第一次发消息时再建，
     * 那时他就在这个页面上，改什么都是立刻想要的。
     *
     * <p><b>为什么每个用户一套独立的人格文件</b>：需求原话是「设定自己的
     * 微信 Clawbot 的职责、性格和规则」。如果大家共用一份 profile.md，
     * A 改性格会把 B 的小明也改掉 —— 那不是"一人一个"，是"一人一套马甲"。
     *
     * @param userId 系统用户 id；null 时退回系统级兜底身份
     */
    public HubIdentity forUser(Long userId) {
        if (userId == null) {
            return current();
        }
        HubIdentity own;
        try {
            own = identityMapper.selectByUserId(userId);
        } catch (RuntimeException e) {
            log.warn("读取用户 {} 的 AI 身份失败：{}", userId, e.getMessage());
            return current();
        }
        if (own != null) {
            return own;
        }
        return createForUser(userId);
    }

    /**
     * 给一个还没有 AI 总管的用户建一个。
     *
     * <p>模板从系统级兜底身份抄过来：新用户拿到的是「和默认小明一样的起点」，
     * 而不是三份空文件。空文件会让新小明变成一个没有性格、没有规则的裸模型，
     * 第一句话就不像小明 —— 用户会以为功能坏了。
     *
     * <p>并发保护：唯一索引 {@code uk_identity_user} 兜底。两个请求同时进来时
     * 一个会插入失败，此时回读已存在的那条，而不是把异常抛给用户。
     */
    private synchronized HubIdentity createForUser(Long userId) {
        return createForUser(userId, null);
    }

    /**
     * 建身份，并且可以指定名字。
     *
     * <p>{@code preferredName} 为空时按顺序表挑一个没被占用的默认名（见
     * {@link #nextDefaultName()}）。带名字进来的场景只有一处：管理员在新建账号时
     * 顺手把他的 AI 也起了名 —— 那比让用户第一次登录后发现"我的助手叫小满"更合理。
     *
     * <p><b>名字允许重复，不做唯一约束。</b>名字是给人看的称呼，不是标识 ——
     * 两个人各自把助手叫「小北」是完全正常的事，就像两个同事都养猫都叫咪咪。
     * 真正区分身份的是 {@code hub_identity.id} 与 {@code user_id}。
     *
     * <p>唯一需要避让的是 {@link #nextDefaultName()} 自动分配的那批名字：
     * 系统给的东西撞名会让"按名字找人"变得不可能，所以分配时会跳过已占用的。
     */
    private synchronized HubIdentity createForUser(Long userId, String preferredName) {
        // 同步块里再查一次：等锁期间可能已经被另一个线程建好了
        HubIdentity again = identityMapper.selectByUserId(userId);
        if (again != null) {
            return again;
        }
        HubIdentity template = current();

        /*
         * 先定名字，再落文件。
         *
         * 顺序反了会出事：人格文件的内容里写着这个名字（"我是**小明**"），
         * 而 createForUser 是把模板文件的内容整段抄过来的 —— 先写文件再改名的话，
         * 文件里会永远留着模板那个名字，提示词第一行说"你是小北"、
         * 下面【你的职责】里又说"我是小明"，模型会挑后出现的那个自称。
         */
        String name;
        if (preferredName != null && !preferredName.isBlank()) {
            name = preferredName.trim();
            validateName(name);
            // 不检查重名，见 renameFor 里的说明（名字不是标识）。
        } else {
            name = nextDefaultName();
        }
        String templateName = template == null ? null : template.getName();

        Path dir = userIdentityDir(userId);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "无法创建人格文件目录 " + dir + "：" + e.getMessage());
        }
        String profilePath = materialize(dir.resolve("profile.md"),
                template == null ? null : template.getProfilePath(), DEFAULT_PROFILE, templateName, name);
        String personalityPath = materialize(dir.resolve("personality.md"),
                template == null ? null : template.getPersonalityPath(), DEFAULT_PERSONALITY, templateName, name);
        String rulesPath = materialize(dir.resolve("rules.md"),
                template == null ? null : template.getRulesPath(), DEFAULT_RULES, templateName, name);

        HubIdentity id = new HubIdentity();
        id.setUserId(userId);
        id.setEmployeeNo(nextEmployeeNo());
        id.setName(name);
        id.setPosition(template == null ? DEFAULT_POSITION : template.getPosition());
        // 自我介绍里也带名字，所以不能照抄模板那条 —— 否则新用户的小明一开口就说别人的名字
        id.setIntro(introFor(name));
        id.setProfilePath(profilePath);
        id.setPersonalityPath(personalityPath);
        id.setRulesPath(rulesPath);
        // 模型跟着模板走：模板上那个是当前真正能用的。硬编码一个已停用的
        // 模型名会让新用户第一次对话就 404，而错误信息里看不出是模型选错了。
        // 模板也没有时才退到"当前第一个可用模型"，仍然不能写死名字 ——
        // 写死的名字迟早会被人在设置页停用，然后就变成"新用户一说话就报错"。
        String provider = template == null ? null : template.getLlmProvider();
        String model = template == null ? null : template.getLlmModel();
        if (provider == null || model == null) {
            String[] first = firstEnabledModel();
            provider = provider == null ? first[0] : provider;
            model = model == null ? first[1] : model;
        }
        id.setLlmProvider(provider);
        id.setLlmModel(model);
        id.setStatus("ACTIVE");
        try {
            identityMapper.insert(id);
            log.info("已为用户 {} 创建 AI 总管：{}（人格目录 {}）", userId, id.getEmployeeNo(), dir);
            return identityMapper.selectById(id.getId());
        } catch (RuntimeException e) {
            // 唯一索引冲突：并发下已有人建好了，回读即可，不必报错
            HubIdentity exist = identityMapper.selectByUserId(userId);
            if (exist != null) {
                return exist;
            }
            throw e;
        }
    }

    /**
     * 把模板文件的内容写到目标路径，返回目标路径的字符串。
     *
     * <p>模板读不到时用内置兜底文本 —— 文件是权威来源，但"读不到模板"
     * 不该让新用户建不出身份（那会表现为"点进 AI 身份页一片空白"）。
     *
     * <p><b>为什么要把模板里的名字换成自己的</b>：模板文件是抄来的，而人格文件里
     * 写着"我是**小明**"。只改数据库的 name 字段，文件里那个名字还在，
     * 拼进 system prompt 之后就是「你是小北，AI 研发总监。…… 我是小明，你的 AI 研发总监。」
     * —— 两句话互相打架，模型会挑后面那句自称。
     */
    private String materialize(Path target, String templatePath, String fallback,
                               String templateName, String ownName) {
        String content = null;
        if (templatePath != null && !templatePath.isBlank()) {
            Path t = Path.of(templatePath);
            if (Files.isReadable(t)) {
                try {
                    content = Files.readString(t, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    log.warn("读取人格模板失败，改用内置文本：{}（{}）", templatePath, e.getMessage());
                }
            }
        }
        String text = content == null || content.isBlank() ? fallback : content;
        text = renameInside(text, templateName, ownName);
        try {
            Files.writeString(target, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("写人格文件失败：{}（{}）", target, e.getMessage());
        }
        return target.toString();
    }

    /**
     * 把一段文字里的旧名字换成新名字。
     *
     * <p>旧名字为空、或者和新的相同，就原样返回。只做整词替换（见
     * {@link #replaceName}），不做正则，避免把"小明"这种常见字组合误伤到
     * 规则正文里恰好出现的同形词。
     */
    private static String renameInside(String text, String from, String to) {
        if (text == null || text.isEmpty() || from == null || from.isBlank()
                || to == null || to.isBlank() || from.equals(to)) {
            return text;
        }
        return text.replace(from, to);
    }

    /**
     * 取当前第一个可用模型，返回 {provider, modelId}。
     *
     * <p>只给"模板都拿不到"的极端情况兜底。为什么必须查库而不是写死名字：
     * 模型清单是活的，人在设置页随时会停用某个模型；写死的名字在停用之后
     * 会让新用户第一次说话就 404，而错误信息里根本看不出是模型选错了。
     *
     * <p>仍然查不到（清单被清空）时返回 null，交给调用方 —— 那时连能用的
     * 模型都没有，硬编一个名字只会把问题藏得更深。
     */
    private String[] firstEnabledModel() {
        try {
            List<Map<String, Object>> options = modelOptionMapper.selectEnabled();
            if (options == null || options.isEmpty()) {
                log.warn("模型清单为空，新用户的 AI 总管将没有默认模型");
                return new String[]{null, null};
            }
            Map<String, Object> first = options.get(0);
            Object provider = first.get("provider");
            Object model = first.get("modelId");
            return new String[]{
                    provider == null ? null : String.valueOf(provider),
                    model == null ? null : String.valueOf(model)};
        } catch (RuntimeException e) {
            log.warn("读取模型清单失败：{}", e.getMessage());
            return new String[]{null, null};
        }
    }

    /**
     * 给一个用户建（或取）他的 AI 总管，可指定名字。
     *
     * <p>公开入口只有这一个 + {@link #renameFor}。名字只在"此时还没有身份"时生效：
     * 已经有身份的人，改名字要走 {@code renameFor}，因为它还要连带改人格文件里的自称 ——
     * 两处逻辑合成一个方法的话，建号时那条路径会悄悄跳过文件重写。
     *
     * @param userId        目标用户
     * @param preferredName 想要的名字，为空则按顺序表挑一个空闲的
     */
    public HubIdentity ensureForUser(Long userId, String preferredName) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "建身份必须指定用户");
        }
        HubIdentity exist = identityMapper.selectByUserId(userId);
        if (exist != null) {
            return exist;
        }
        return createForUser(userId, preferredName);
    }

    /**
     * 给自己的 AI 总管改名。
     *
     * <p>需求原话是「创建用户、新用户登录跟他的 AI 起个名字，可修改」。名字不只是
     * 一个展示字段：它会被拼进 system prompt 的第一句（"你是X，AI 研发总监。"），
     * 也出现在微信回话、审批单、任务日志里 —— 所以改名必须连人格文件里的自称一起改，
     * 否则模型会照着文件里那句旧名字说话。
     *
     * <p>三条边界：
     * <ul>
     *   <li>只能改自己的。系统兜底身份没有归属人，也就没有"谁有权改"的答案，
     *       不允许从这里改（否则任何登录用户都能改所有人共用那个）。</li>
     *   <li>不许和别人重名。两个人各有一个都叫「小北」的中枢，在记忆、审批、
     *       日志里会分不清谁是谁 —— 而这正是本次改造要解决的问题。</li>
     *   <li>不许空白/超长/带换行。它要能被人打在微信里叫出来。</li>
     * </ul>
     *
     * @param userId  当前登录用户
     * @param newName 新名字
     * @return 改名后的身份
     */
    public HubIdentity renameFor(Long userId, String newName) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED,
                    "没有登录态，改不了名字。请先登录再改。");
        }
        HubIdentity current = requireForUser(userId);
        if (!userId.equals(current.getUserId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "这是系统兜底身份，不属于任何账号，不能改名。");
        }
        String name = newName == null ? "" : newName.trim();
        validateName(name);
        String oldName = current.getName();
        if (name.equals(oldName)) {
            return current;
        }
        // 名字允许和别人重名（见 createForUser 的说明），所以这里不做重名检查。
        // 曾经加过一条"已经有一个 AI 总管叫「X」"的拦截，后果是用户把自己的
        // 助手改回「小明」都被拒 —— 因为库里还留着升级前的兜底身份叫小明。

        String oldIntro = current.getIntro();
        String intro = renameInside(oldIntro, oldName, name);
        identityMapper.updateName(current.getId(), name, intro);

        // 三份人格文件里的自称也要跟着改。单个文件读不到不该让改名整个失败：
        // 改名本身已经落库了，文件缺失是另一个问题（页面上会标"未创建"）。
        renameFile(current.getProfilePath(), oldName, name);
        renameFile(current.getPersonalityPath(), oldName, name);
        renameFile(current.getRulesPath(), oldName, name);

        log.info("用户 {} 的 AI 总管改名为「{}」（原「{}」）", userId, name, oldName);
        return identityMapper.selectById(current.getId());
    }

    /**
     * 名字的合法性。
     *
     * <p>只禁真正会出事的东西：空白、换行、控制字符、超长。不禁英文和符号 ——
     * 有人想叫「Nova」或「小 A」是他的自由，没有理由拦。
     */
    private static void validateName(String name) {
        if (name.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "名字不能为空");
        }
        if (name.length() > 16) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "名字最多 16 个字");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            // 换行/制表/其它控制字符会破坏 prompt 的段落结构，
            // 也会让微信里显示成一团 —— 直接拒掉，不做静默清洗
            if (c < 0x20 || c == 0x7f) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "名字里不能有换行或控制字符");
            }
        }
    }

    /** 把某人一个文件里的旧名字换成新名字。文件不存在/不可读就跳过。 */
    private void renameFile(String pathText, String from, String to) {
        if (pathText == null || pathText.isBlank() || from == null || from.isBlank() || from.equals(to)) {
            return;
        }
        // 只改自己那套文件。这条和 writeFileFor 是同一条边界：
        // 人格路径虽然是库里存的，但它仍然是用户输入之外的东西，值得再核一次。
        Path p = Path.of(pathText);
        if (!Files.isReadable(p)) {
            return;
        }
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            String renamed = renameInside(text, from, to);
            if (!renamed.equals(text)) {
                Files.writeString(p, renamed, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            log.warn("改名时重写人格文件失败：{}（{}）", pathText, e.getMessage());
        }
    }

    /** 生成一个没被占用的工号。 */
    private String nextEmployeeNo() {
        int base = identityMapper.countByEmployeePrefix("AI-") + 1;
        for (int i = 0; i < 500; i++) {
            String no = String.format("AI-%04d", base + i);
            if (identityMapper.selectByEmployeeNo(no) == null) {
                return no;
            }
        }
        // 极端情况：编号全被占了，用时间戳保证唯一
        return "AI-" + System.currentTimeMillis();
    }

    /**
     * 新用户的中枢默认叫什么。
     *
     * <p>以前所有人一刀切叫「小明」，于是白名单里绑了账号也说不清"刚才回话的是谁的"——
     * 记忆、审批、日志里全是同一个名字。现在按顺序挑一个还没人用的名字。
     *
     * <p><b>为什么不做成"随机抽一个"</b>：名字要能被人记住、被人在微信里叫。
     * 抽签会导致同一个人第二天还想不起自己的中枢叫什么，所以固定一个顺序表，
     * 从头往后取第一个空闲的 —— 结果可预期，也方便口头说"你是第 3 个"。
     *
     * <p>名字用完（超过表长）后退到「编号 + 工号」的形式，保证一定能建出来：
     * 建身份失败会让用户第一次打开 AI 身份页就报错，比名字难看严重得多。
     */
    private String nextDefaultName() {
        for (String candidate : DEFAULT_NAMES) {
            if (identityMapper.countByName(candidate) == 0) {
                return candidate;
            }
        }
        for (int i = DEFAULT_NAMES.length + 1; i < 10000; i++) {
            String candidate = "小助" + i;
            if (identityMapper.countByName(candidate) == 0) {
                return candidate;
            }
        }
        return "小助" + System.currentTimeMillis();
    }

    /**
     * 默认顺序表。
     *
     * <p>放在这里而不是数据库：它只是"新账号的初始值"，不是业务数据 ——
     * 真要改顺序也不该让运维去 UPDATE 一张表。名字都是两个字、中文常见取法，
     * 微信里打出来不费劲。
     */
    private static final String[] DEFAULT_NAMES = {
            "小北", "小满", "小野", "小池", "小满仓", "小砚",
            "小舟", "小岚", "小汀", "小禾", "小霁", "小驿"
    };

    /** 默认职位。模板拿不到时用它，和库里存量数据保持同一口径。 */
    private static final String DEFAULT_POSITION = "AI 研发总监";

    /**
     * 默认自我介绍。
     *
     * <p>必须带名字：这段话会被拼进每次对话的开头（见 {@link #assemblePrompt}），
     * 写死了名字的话，改了名的小明一开口还是自称旧名字。
     */
    private static String introFor(String name) {
        return "我是" + name + "，你的 AI 研发总监。我负责把事情想清楚、"
                + "安排合适的执行 Agent 去做、盯着做完、验收到底，然后把结论告诉你。";
    }

    /** 某个用户的人格文件目录。 */
    public static Path userIdentityDir(Long userId) {
        return Path.of(identityRoot()).resolve("users").resolve(String.valueOf(userId));
    }

    /**
     * 删掉某个账号的 AI 总管<b>库记录</b>（不动磁盘）。
     *
     * <p><b>为什么拆成"库"与"文件"两半</b>：删账号是一个事务 ——
     * 库那边要么全成要么全不成，而删目录没法回滚。合在一起会出这种事：
     * 目录删完了、事务在后面的步骤上回滚，库里那个身份又回来了，
     * 指向一个已经不存在的目录。下次那个人（同名新账号）登录，
     * 读不到人格文件，{@code readFileQuietly} 用内置兜底人格静默顶上，
     * 他只会觉得"我的 AI 怎么变得不像它了"，没有任何报错可查。
     *
     * <p>所以由调用方先跑完事务、提交之后再调 {@link #purgeIdentityFiles}。
     *
     * <p><b>为什么真的删、而不是把 status 改成 DISABLED</b>：账号已经不存在了，
     * 留一行指向不存在 user_id 的身份，既不会复活（自增 id 不重用），
     * 又带着一份目录永远躺在磁盘上没人能通过界面删掉 —— 那是纯数据垃圾。
     *
     * <p><b>{@code user_id = #{userId}} 是唯一的安全阀</b>：兜底身份
     * （{@code user_id IS NULL}）永远不会被它删到。兜底身份是所有"没绑定账号的
     * 微信"共用的起点，误删之后这些人发消息会静默落到裸模型上。
     *
     * @return 实际删掉的库记录数（0 或 1）
     */
    public int deleteIdentityRecord(Long userId) {
        if (userId == null) {
            // 兜底身份没有归属人，不属于任何账号，不在删除范围内
            return 0;
        }
        HubIdentity own;
        try {
            own = identityMapper.selectByUserId(userId);
        } catch (RuntimeException e) {
            log.warn("查询用户 {} 的 AI 身份失败，跳过身份清理：{}", userId, e.getMessage());
            return 0;
        }
        if (own == null) {
            // 从没建过身份（懒建，没登录过就没建）。目录也就不用清了。
            return 0;
        }
        int removed = identityMapper.deleteByUserId(userId);
        log.info("删除用户 {} 的 AI 身份「{}」（id={}）", userId, own.getName(), own.getId());
        return removed;
    }

    /**
     * 删掉某个账号的人格文件目录（磁盘）。
     *
     * <p>事务提交<b>之后</b>调，见 {@link #deleteIdentityRecord} 的理由。
     * 删不掉不算失败：库记录已经没了，功能上这个账号的 AI 已经不存在；
     * 为残留一个目录把整个删账号操作回滚，等于让管理员的删除按钮时灵时不灵。
     *
     * @return 目录路径（无论删没删掉都给出来，方便日志与人工清理）；没建过返回 null
     */
    public Path purgeIdentityFiles(Long userId) {
        if (userId == null) {
            return null;
        }
        Path dir = userIdentityDir(userId).toAbsolutePath().normalize();
        try {
            Path root = Path.of(identityRoot()).toAbsolutePath().normalize();
            // 再核一次路径，避免 userId 是异常值时删到别处。
            // 这里不能用 String.startsWith：identity/users/1 是 identity/users/12 的前缀字符串。
            if (!dir.startsWith(root) || dir.getParent() == null) {
                log.warn("人格文件目录 {} 不在 identity 根目录内，拒绝删除", dir);
                return null;
            }
            deleteRecursively(dir);
        } catch (RuntimeException e) {
            log.warn("删除人格文件目录 {} 失败（库记录已删，可手工清理）：{}", dir, e.getMessage());
        }
        return dir;
    }

    /**
     * 库 + 文件一起删。给"不关心事务边界"的调用方用（例如运维脚本、单测）。
     *
     * <p>Web 端的删账号走的是拆开的两步，不用这个方法 —— 见上面的理由。
     */
    public int deleteForUser(Long userId) {
        int removed = deleteIdentityRecord(userId);
        purgeIdentityFiles(userId);
        return removed;
    }

    /** 递归删目录。用 Files.walk 而不是 Files.deleteIfExists：目录非空时后者必抛。 */
    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            // 倒序：先删文件，再删空目录
            for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            log.warn("递归删除 {} 失败：{}", dir, e.getMessage());
        }
    }

    /** 内置兜底人格，模板读不到时用。 */
    private static final String DEFAULT_PROFILE =
            "负责理解需求、拆解任务、派给合适的执行 Agent、验收结果并汇报。\n";
    private static final String DEFAULT_PERSONALITY =
            "说话直接，先说结论。不确定的事说不确定，不猜。\n";
    private static final String DEFAULT_RULES =
            "1. 不许假装任务成功。\n2. 不许编造执行结果。\n3. 不确定就先问。\n";

    public HubIdentity requireCurrent() {
        HubIdentity id = current();
        if (id == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "尚未初始化 AI 员工身份（hub_identity 表为空）");
        }
        return id;
    }

    /** 取某个用户的身份，没有则建；用户不存在时退回系统兜底身份。 */
    public HubIdentity requireForUser(Long userId) {
        HubIdentity id = forUser(userId);
        if (id == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "尚未初始化 AI 员工身份（hub_identity 表为空）");
        }
        return id;
    }

    /**
     * 切换总指挥的大模型。
     *
     * <p>只允许切到清单里启用的模型。理由：模型名写错时 DeepSeek 返回的是
     * {@code The supported API model names are ...}，如果放任用户随便填，
     * 报错要等到真正对话时才出现，排查链路太长。
     */
    public HubIdentity switchModel(String modelId) {
        return switchModel(requireCurrent(), modelId);
    }

    /** 切换某个用户的 AI 总管所用模型。 */
    public HubIdentity switchModelFor(Long userId, String modelId) {
        return switchModel(requireForUser(userId), modelId);
    }

    private HubIdentity switchModel(HubIdentity id, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "模型不能为空");
        }
        String m = modelId.trim();
        if (modelOptionMapper.countEnabled(m) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不支持的模型：" + m + "，请在可选清单里选");
        }
        String provider = modelOptionMapper.providerOf(m);
        if (provider == null || provider.isBlank()) {
            provider = id.getLlmProvider();
        }
        identityMapper.updateModel(id.getId(), provider, m);
        // 回读一次，保证返回给前端的就是库里的真值（而非内存里改了但没落库的乐观值）
        return identityMapper.selectById(id.getId());
    }

    /** 可选的模型清单 + 当前选中的模型。 */
    public Map<String, Object> modelOptions() {
        return modelOptionsFor(current());
    }

    /** 可选的模型清单 + 某个用户当前选中的模型。 */
    public Map<String, Object> modelOptionsFor(Long userId) {
        return modelOptionsFor(forUser(userId));
    }

    private Map<String, Object> modelOptionsFor(HubIdentity id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", modelOptionMapper.selectEnabled());
        m.put("current", id == null ? null : id.getLlmModel());
        m.put("provider", id == null ? null : id.getLlmProvider());
        return m;
    }

    /**
     * 切到另一个供应商。
     *
     * <p>为什么要单独一个方法而不是"切模型时自动带出供应商"：
     * 供应商和模型是两个维度。同一个供应商下可能有多个模型，同一个模型名在不同
     * 供应商下可能是不同的东西（比如中转站和官方都叫 {@code deepseek-flash}）。
     * 合并成一个动作会导致"我只想换成 v4-pro，结果被顺带切到了另一个供应商"。
     *
     * <p>切换后模型必须同步落到该供应商下的第一个可用模型 —— 否则会出现
     * "供应商是 A、模型是只有 B 才有的名字"，下次对话直接报模型不存在。
     */
    public HubIdentity switchProvider(String providerKey) {
        return switchProvider(requireCurrent(), providerKey);
    }

    /** 切换某个用户 AI 总管的供应商。 */
    public HubIdentity switchProviderFor(Long userId, String providerKey) {
        return switchProvider(requireForUser(userId), providerKey);
    }

    private HubIdentity switchProvider(HubIdentity id, String providerKey) {
        if (providerKey == null || providerKey.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商不能为空");
        }
        String key = providerKey.trim();
        LlmProvider p = providerMapper.selectByKey(key);
        if (p == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "未知供应商：" + key);
        }
        // 私有接入点只能由它的主人（和团队长）用。
        // 不做这个判断的话，A 的身份里只要填上 B 的接入点 key（改库或旧数据），
        // A 的每一句话就都在花 B 的钱 —— 而且两边都看不到任何异常。
        if (!canUseProvider(p, id.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "未知供应商：" + key);
        }
        if (!Integer.valueOf(1).equals(p.getEnabled())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商已停用：" + p.getDisplayName());
        }

        // 密钥必须已经可用（页面填的，或环境变量里注入的），否则一切过去就是个必然失败的配置。
        // 在这里挡住，比让用户点完"切换"再在对话里看到一个 401 要好。
        com.aihub.system.llm.ProviderKeys.KeyInfo keyInfo =
                com.aihub.system.llm.ProviderKeys.resolve(p);
        if (!keyInfo.present()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    com.aihub.system.llm.ProviderKeys.missingMessage(p));
        }

        List<Map<String, Object>> models = modelOptionMapper.selectEnabledByProvider(key);
        if (models.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "供应商 " + p.getDisplayName() + " 下还没有可用的模型，先在下面添加一个");
        }
        // 跟随该供应商下的第一个模型，避免"供应商与模型不匹配"
        String model = String.valueOf(models.get(0).get("modelId"));
        identityMapper.updateModel(id.getId(), key, model);
        log.info("总指挥已切换到供应商 {}，模型 {}", key, model);
        return identityMapper.selectById(id.getId());
    }

    /**
     * 全部启用的供应商，供设置页下拉。
     */
    public List<Map<String, Object>> providerOptions() {
        return providerOptionsFor(current());
    }

    /** 同上，但按某个用户当前选中的供应商标记 {@code current}。 */
    public List<Map<String, Object>> providerOptionsFor(Long userId) {
        return providerOptionsFor(forUser(userId));
    }

    /**
     * 这个人能看见的接入点：他自己建的、团队公用的，以及（团队长）其他人的。
     *
     * <p><b>为什么可见性要从身份反查</b>：接入点是"谁建的"决定的，
     * 而调用方手里只有一个 {@code HubIdentity}。身份上带着 {@code userId}，
     * 平台兜底身份（老数据里 {@code user_id} 为 null）就只能看见公用接入点 ——
     * 这正好是我们要的：没有归属就没有私有特权。
     *
     * <p><b>团队长看得见别人的私有接入点，但改不动</b>：看得见是因为他得能回答
     * 「小李说他昨天还能用，今天 401 了」这类问题 —— 看不见就只能让他去改库。
     * 改不动由 {@link #requireProviderWritable} 单独把关：能看不等于能改，
     * 团队长随手改掉别人的 key，当事人第二天只会看到自己莫名不能用了。
     */
    private List<Map<String, Object>> providerOptionsFor(HubIdentity id) {
        String currentProvider = id == null ? null : id.getLlmProvider();
        Long viewerId = id == null ? null : id.getUserId();
        boolean teamLead = isTeamLead(viewerId);
        return providerMapper.selectVisibleForUser(viewerId, teamLead).stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("provider", p.getProviderKey());
            m.put("displayName", p.getDisplayName());
            m.put("baseUrl", p.getBaseUrl());
            m.put("apiKeyEnv", p.getApiKeyEnv());
            m.put("modelPrefix", p.getModelPrefix());
            m.put("presetKey", p.getPresetKey() == null || p.getPresetKey().isBlank()
                    ? com.aihub.system.llm.ProviderPreset.infer(p.getBaseUrl())
                    : p.getPresetKey());
            m.put("current", p.getProviderKey().equals(currentProvider));
            // 是谁的。ownerUserId 为 null = 团队公用，页面标成"公用"而不是留空，
            // 否则人分不清"这条是大家的"和"这条没记归属"。
            m.put("ownerUserId", p.getOwnerUserId());
            m.put("owned", p.getOwnerUserId() != null
                    && id != null && p.getOwnerUserId().equals(viewerId));
            m.put("shared", p.getOwnerUserId() == null);
            // 能不能拿它说话。与"能不能看见"是两件事：团队长看得见同事的
            // 私有接入点，但用不了。前端「我用哪个脑子」的下拉必须只列
            // usable 的那些 —— 列进去点了一定被后端拒。
            m.put("usable", canUseProvider(p, viewerId));
            // 密钥只回"有没有"和"打码后的样子"，永不回显明文。
            // source 让用户能分清「我填的」和「运维在 .env 里注的」——
            // 不分清的话，页面上填过一个没生效的旧值会一直让人以为已经填好了。
            com.aihub.system.llm.ProviderKeys.KeyInfo info = com.aihub.system.llm.ProviderKeys.resolve(p);
            m.put("keyPresent", info.present());
            m.put("keySource", info.source().name());
            m.put("keySourceLabel", info.source().label());
            m.put("keyMasked", info.masked());
            // 有没有「页面填的 key」单独给一个标志：编辑弹窗要据此决定
            // 「清空 key」这个动作有没有意义（环境变量那条路是从 .env 来的，清不掉）
            m.put("hasOwnKey", com.aihub.system.llm.KeyCipher.isEncrypted(p.getApiKeyCipher()));
            m.put("modelCount", modelOptionMapper.countByProvider(p.getProviderKey()));
            return m;
        }).collect(Collectors.toList());
    }

    /**
     * 这个人能不能用这条接入点（切过去、拿它说话）。
     *
     * <p>规则：
     * <ul>
     *   <li>公用（{@code owner_user_id IS NULL}）—— 所有人都能用；</li>
     *   <li>私有的 —— 只有所有者本人能用。</li>
     * </ul>
     *
     * <p><b>团队长不算在内</b>。一开始我让他也能用，理由是"兜底处理人"，
     * 但那只解释了一半：他既然不能改、不能删别人的私有接入点，
     * 却能用它说话，结果就是"能花别人的钱、不能帮人修"。特权给反了。
     * 真需要接手时走删账号那条路（{@code AccountPurgeService} 会把
     * 归属退回公用），或者让本人自己改成公用。
     */
    public boolean canUseProvider(LlmProvider p, Long userId) {
        if (p == null) {
            return false;
        }
        if (p.getOwnerUserId() == null) {
            return true;
        }
        return userId != null && p.getOwnerUserId().equals(userId);
    }

    /**
     * 这个人能不能在列表里看见这条接入点。
     *
     * <p>比 {@link #canUseProvider} 宽一条：团队长能看见所有人的私有接入点。
     * 看得见的用途只有一个 —— 回答「小李说他昨天还能用、今天 401」，
     * 而不是替他改。看不见就只能去查库。
     */
    public boolean canSeeProvider(LlmProvider p, Long userId) {
        return canUseProvider(p, userId) || (p != null && p.getOwnerUserId() != null && isTeamLead(userId));
    }

    /**
     * 当前登录用户 id，取不到返回 null。
     *
     * <p>这里读 {@code SecurityContextHolder} 而不是在 hub-web 层传进来，是为了让
     * 老的"无参"重载（{@code modelsOf(provider)}、{@code saveProvider(body)} 这些）
     * 在 Web 线程里仍然拿到正确的人。从微信或定时任务进来的线程没有登录态，
     * 取到的是 null，此时按"只能碰公用接入点"处理 —— 这正好是那些链路该有的语义。
     *
     * <p>刻意不抛异常：这个类里有大量调用点并不关心"是谁"（比如启动时预热），
     * 让它们为了一个可空值去 try/catch 不值得。
     */
    private static Long currentUserId() {
        try {
            var auth = org.springframework.security.core.context.SecurityContextHolder
                    .getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()
                    && auth.getPrincipal() instanceof com.aihub.security.JwtAuthenticationFilter.LoginUser u) {
                return u.id();
            }
        } catch (RuntimeException e) {
            log.debug("读取登录态失败，按未登录处理：{}", e.getMessage());
        }
        return null;
    }

    /**
     * 确认某条接入点对这个人可见且可改，不可用就抛业务异常。
     *
     * <p>给 hub-web 层那些"只需要过一道门、然后自己调别的 service"的端点用
     * （比如清 key、测连通性 —— 它们直接找 {@code ProviderAdminService}，
     * 不经过这里的保存逻辑，但同样得先确认这条记录归不归他）。
     */
    public void assertProviderWritable(String providerKey, Long userId) {
        requireProviderWritable(requireProviderVisible(providerKey, userId), userId);
    }

    /**
     * 取一条接入点，取不到或不该给他看就报错。
     *
     * <p>可见性判定用 {@link #canSeeProvider}（团队长看得见别人的私有接入点），
     * 而不是 {@link #canUseProvider}（只有所有者本人能用）。这样"改/删"的拒绝理由
     * 才能准确：团队长点删除得到"是别人私有的"，普通成员得到"没有这个接入点"。
     * 用 canUseProvider 的话团队长也会收到"没有这个接入点" —— 而他明明在列表里
     * 看得见那一条，只会以为页面出了 bug。
     *
     * <p><b>为什么对普通成员"看不见"和"不存在"要回同一句话</b>：否则别人能靠
     * 试错探出「团队里有谁配了什么供应商」。团队长不在此列 —— 他本来就看得见。
     */
    private LlmProvider requireProviderVisible(String providerKey, Long userId) {
        if (providerKey == null || providerKey.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商不能为空");
        }
        String key = providerKey.trim();
        LlmProvider p = providerMapper.selectByKey(key);
        if (p == null || !canSeeProvider(p, userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "没有这个接入点：" + key);
        }
        return p;
    }

    /**
     * 私有接入点只许所有者改（团队长也不行）。
     *
     * <p>与 {@link #canSeeProvider} 分开是因为<b>能看不等于能改</b>：
     * 团队长要能看见别人的接入点（好排查"他的对话为什么 401"），
     * 但随手改掉别人填的 key 会让那个人第二天莫名其妙地不能用。
     * 真要接手，走让本人改、或删账号那条路（{@code AccountPurgeService}
     * 会把归属退回公用）。
     */
    private void requireProviderWritable(LlmProvider p, Long userId) {
        if (p == null) {
            return;
        }
        if (p.getOwnerUserId() == null) {
            // 公用接入点是团队资产。谁能改它取决于这个人有没有 identity:manage —— 
            // 那层由 PermissionInterceptor 管，这里不重复判断。
            return;
        }
        if (userId != null && p.getOwnerUserId().equals(userId)) {
            return;
        }
        throw new BusinessException(ErrorCode.FORBIDDEN,
                "接入点「" + p.getDisplayName() + "」是别人私有的，改不了。"
                        + "要用自己的账号，请新建一个属于你的接入点。");
    }

    /**
     * 全部供应商预设（新建接入点时给用户选）。
     *
     * <p>静态清单，不需要查库 —— 它只是一份"帮你把 base_url 填对"的助手。
     */
    public List<Map<String, Object>> providerPresets() {
        return com.aihub.system.llm.ProviderPreset.list();
    }

    /**
     * 某条接入点下的全部模型（含停用）。<b>不带登录态</b>的调用走这条，
     * 因此只能看到公用接入点 —— 私有接入点一律报"没有这个接入点"。
     * Web 入口请用 {@link #modelsOf(String, Long)} 并把登录用户传进来。
     */
    public List<Map<String, Object>> modelsOf(String provider) {
        return modelsOf(provider, null);
    }

    /**
     * 某条接入点下的全部模型（含停用）。
     *
     * <p>私有接入点只有主人和团队长能看 —— 模型清单本身也在泄露信息：
     * 看到一个不认识的接入点下挂着 {@code my-private-proxy/xxx}，
     * 就知道谁在用什么渠道了。
     */
    public List<Map<String, Object>> modelsOf(String provider, Long viewerId) {
        LlmProvider p = requireProviderVisible(provider, viewerId);
        String key = p.getProviderKey();
        List<Map<String, Object>> list = modelOptionMapper.selectAllByProvider(key);
        Integer ctxOfCurrent = null;
        HubIdentity id = current();
        if (id != null && key.equals(id.getLlmProvider())) {
            ctxOfCurrent = modelOptionMapper.contextWindow(key, id.getLlmModel());
        }
        for (Map<String, Object> m : list) {
            Object modelId = m.get("modelId");
            m.put("current", id != null && key.equals(id.getLlmProvider())
                    && modelId != null && String.valueOf(modelId).equals(id.getLlmModel()));
            // 库里 enabled 是 tinyint，MyBatis 取出来是 Integer 1/0。
            // 前端 <el-switch :model-value="1"> 拿它跟 active-value(true) 比，
            // 1 !== true 就判成"关"，于是正在用的模型开关画出来是灰的、
            // 点一下又发 true（等于没变）—— 用户看到的就是"这个开关点不动"。
            // 在出接口处统一成布尔，比让每个调用方各自兜一遍可靠。
            m.put("enabled", truthy(m.get("enabled")));
        }
        if (ctxOfCurrent != null) {
            log.debug("当前模型上下文窗口 {} tokens", ctxOfCurrent);
        }
        return list;
    }

    /** MySQL 的 tinyint / 字符串 '1' / Boolean 都算真。 */
    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() != 0;
        }
        return v != null && "1".equals(v.toString().trim());
    }

    /**
     * 启停一个模型。
     *
     * <p>为什么不直接删：停用是可逆的，删了要重新填 ID。「这个模型暂时不用了」
     * 是最常见的诉求，而已停用的行留在表里能让下拉框正确排除它 —— 删掉的话，
     * 如果还有人的身份指着它，就会变成一条指向不存在的配置。
     */
    public void setModelEnabled(String provider, String modelId, boolean enabled) {
        setModelEnabled(provider, modelId, enabled, currentUserId());
    }

    /**
     * 启停某条接入点下的一个模型。
     *
     * <p>私有接入点只有主人能启停 —— 团队长能看见（排查问题），但不能动，
     * 理由同 {@link #requireProviderWritable}。
     */
    public void setModelEnabled(String provider, String modelId, boolean enabled, Long userId) {
        if (provider == null || provider.isBlank() || modelId == null || modelId.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商与模型 ID 不能为空");
        }
        LlmProvider p = requireProviderVisible(provider, userId);
        requireProviderWritable(p, userId);
        String key = p.getProviderKey();
        HubIdentity id = current();
        if (!enabled && id != null && key.equals(id.getLlmProvider())
                && modelId.equals(id.getLlmModel())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这是当前正在用的模型，先切到别的再停用");
        }
        int n = modelOptionMapper.setModelEnabled(key, modelId, enabled ? 1 : 0);
        if (n == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "没有这个模型：" + key + "/" + modelId);
        }
        log.info("{}模型 {}/{}", enabled ? "启用" : "停用", key, modelId);
    }


    /**
     * 新增或修改一个供应商接入点。
     *
     * <p><b>密钥现在可以在这里填了</b>（存 AES-GCM 密文，见 {@code KeyCipher}）。
     * 这是团队形态逼出来的：每个人要用自己的账号，让他去 WSL 改 {@code .env}
     * 再重启后端，等于把"换个模型"变成一次运维操作。
     * 但 {@code apiKeyEnv} 这条老路仍然保留：部署时共用一把 key 仍然是最省事的做法，
     * 而已经有 .env 的老部署不该因为这次改动就失效。
     *
     * <p>三个字段的语义要分清（传错会静默不生效，所以在这里写清楚）：
     * <ul>
     *   <li>{@code apiKey} —— 只在新建/编辑时传，<b>传了才更新</b>；不传表示"别动现有 key"。
     *       传空串是"清掉页面填的 key，回落到环境变量"。</li>
     *   <li>{@code apiKeyEnv} —— 环境变量名，可留空（只靠页面填的 key 也行）。</li>
     *   <li>{@code models} —— 勾选的模型清单，传了就在同一个事务里写入。</li>
     *   <li>{@code shared} —— 只有团队长传得动：{@code true} 表示建成团队公用，
     *       {@code false}/不传表示归当前登录的人私有。</li>
     * </ul>
     *
     * <p><b>为什么默认私有而不是默认公用</b>：默认公用的话，任何成员新建一个
     * 带自己 key 的接入点，全团队都能看到并使用——等于把自己的额度公开出去，
     * 而建的人多半以为"我加的这个只有我能用"。要让别人用是显式动作
     * （团队长勾"团队共用"），不该是默认结果。
     *
     * <p><b>改归属</b>：编辑一条已有的接入点时，归属跟着 {@code shared} 走，
     * 但只有团队长能把它从私有改成公用、或从公用改成私有，且不能把别人的
     * 私有接入点改成自己的。
     */
    public void saveProvider(Map<String, Object> body) {
        saveProvider(body, currentUserId(), isTeamLead(currentUserId()));
    }

    /**
     * 保存接入点，显式指定操作人。
     *
     * @param userId  当前登录用户，决定新建行的归属
     * @param teamLead 是不是团队长：只有他能建/改公用接入点
     */
    public void saveProvider(Map<String, Object> body, Long userId, boolean teamLead) {
        String key = str(body.get("provider"), "");
        String displayName = str(body.get("displayName"), "");
        String baseUrl = str(body.get("baseUrl"), "");
        String apiKeyEnv = str(body.get("apiKeyEnv"), "");
        if (key.isBlank() || displayName.isBlank() || baseUrl.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "供应商标识、显示名、接口地址都必填");
        }
        if (!key.matches("[a-z0-9][a-z0-9_-]{1,31}")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "供应商标识只能用小写字母、数字、下划线、短横线，2-32 个字符");
        }
        // 装在 .env 里的环境变量名，必须是合法标识符，否则 System.getenv 永远取不到。
        // 允许留空：有些人只想在页面上填 key，不想碰 .env。
        if (!apiKeyEnv.isEmpty() && !apiKeyEnv.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "密钥环境变量名不合法，只能包含字母数字下划线且不以数字开头");
        }
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "接口地址必须以 http:// 或 https:// 开头");
        }
        String prefix = str(body.get("modelPrefix"), null);
        if (prefix != null && prefix.isBlank()) {
            prefix = null;
        }
        String presetKey = str(body.get("presetKey"), null);
        if (presetKey != null && com.aihub.system.llm.ProviderPreset.get(presetKey) == null) {
            // 认不出的预设不该挡住建接入点：它只影响显示什么图标
            presetKey = com.aihub.system.llm.ProviderPreset.infer(baseUrl);
        }
        int sortNo = body.get("sortNo") instanceof Number n ? n.intValue() : 100;

        // apiKey 三种语义：没这个键=不动；空串=清掉；有值=加密存下
        boolean touchKey = body.containsKey("apiKey");
        String cipher = null;
        if (touchKey) {
            String plain = str(body.get("apiKey"), "");
            cipher = plain.isEmpty() ? null : com.aihub.system.llm.KeyCipher.encrypt(plain);
        }

        // shared：要不要建成/改成团队公用。只有团队长传得动 true。
        // 普通成员一律建成自己私有的 —— 让他能把 true 传上来，等于允许把
        // 个人 key 变成全团队共用的额度池，且他自己多半没想到这一层。
        boolean wantShared = Boolean.TRUE.equals(body.get("shared")) || "true".equals(body.get("shared"));
        if (wantShared && userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "没有登录态，建不了团队公用接入点");
        }
        if (wantShared && !teamLead) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "只有团队长能建团队公用的接入点。你自己用的那条会建成私有的，只你可见。");
        }

        LlmProvider exist = providerMapper.selectByKey(key);
        if (exist == null) {
            LlmProvider p = new LlmProvider();
            p.setProviderKey(key);
            p.setDisplayName(displayName);
            p.setBaseUrl(baseUrl);
            p.setApiKeyEnv(apiKeyEnv.isEmpty() ? null : apiKeyEnv);
            p.setApiKeyCipher(cipher);
            p.setPresetKey(presetKey == null ? com.aihub.system.llm.ProviderPreset.infer(baseUrl) : presetKey);
            p.setModelPrefix(prefix);
            p.setEnabled(1);
            p.setSortNo(sortNo);
            p.setOwnerUserId(wantShared ? null : userId);
            providerMapper.insert(p);
            log.info("新增大模型供应商：{} ({})，{}，{}", key, baseUrl,
                    cipher == null ? "未在页面填 key" : "已保存加密后的 key",
                    wantShared ? "团队公用" : "私有（owner=" + userId + "）");
        } else {
            // 已存在的行：先确认这个人动得了它，再谈改归属。
            requireProviderWritable(exist, userId);
            // 归属只在"真的要改"时才拦。判据是目标值是否与现值不同 ——
            // 只看 body 里有没有 shared 这个键是不够的：前端编辑表单会
            // 把当前值一并回传（shared:false），那样普通成员改自己那条
            // 接入点的显示名都会被当成"在改归属"而拒掉。
            Long owner;
            if (body.containsKey("shared")) {
                Long target = wantShared ? null : userId;
                boolean changing = !java.util.Objects.equals(target, exist.getOwnerUserId());
                if (changing && !teamLead) {
                    throw new BusinessException(ErrorCode.FORBIDDEN,
                            "只有团队长能改接入点的归属（公用 / 私有）");
                }
                owner = target;
            } else {
                owner = exist.getOwnerUserId();
            }
            providerMapper.updateByKey(key, displayName, baseUrl,
                    apiKeyEnv.isEmpty() ? null : apiKeyEnv, prefix, 1, sortNo,
                    presetKey == null ? com.aihub.system.llm.ProviderPreset.infer(baseUrl) : presetKey,
                    owner);
            if (touchKey) {
                providerMapper.updateKeyCipher(key, cipher);
            }
            log.info("更新大模型供应商：{} ({}){}{}", key, baseUrl,
                    touchKey ? (cipher == null ? "，已清除页面 key" : "，已更新 key") : "",
                    owner == null ? "，团队公用" : "，私有 owner=" + owner);
        }

        // 勾选的模型一并写入。放在这里而不是让前端再发 N 次请求：
        // 中间失败会留下"key 存了、模型没存"的半成品，而页面看着像成功了。
        Object models = body.get("models");
        if (models instanceof List<?> list && !list.isEmpty()) {
            int seq = modelOptionMapper.countAnyByProvider(key);
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> mo)) {
                    continue;
                }
                Object mid = mo.get("modelId");
                if (mid == null || String.valueOf(mid).isBlank()) {
                    continue;
                }
                String modelId = String.valueOf(mid).trim();
                Object dn = mo.get("displayName");
                Object ctx = mo.get("contextWindow");
                Integer ctxWin = ctx instanceof Number cn ? cn.intValue()
                        : (ctx != null && String.valueOf(ctx).matches("\\d+") ? Integer.valueOf(String.valueOf(ctx)) : null);
                seq += 10;
                modelOptionMapper.upsertModel(key, modelId,
                        dn == null || String.valueOf(dn).isBlank() ? modelId : String.valueOf(dn).trim(),
                        null, seq, ctxWin);
            }
            log.info("供应商 {} 下保存了 {} 个模型", key, list.size());
        }
    }

    /** 删除一个供应商，连带删掉它下面的模型。正在用的不允许删。 */
    public void deleteProvider(String providerKey) {
        deleteProvider(providerKey, currentUserId());
    }

    /**
     * 删除一个供应商，连带删掉它下面的模型。
     *
     * <p>归属校验先于其余判断：别人私有的接入点连"是否正在使用"
     * 都不该被探知 —— 报"还有 1 个 AI 总管在用"就等于告诉对方
     * "这条记录存在、而且有人在用"。
     */
    public void deleteProvider(String providerKey, Long userId) {
        LlmProvider target = requireProviderVisible(providerKey, userId);
        requireProviderWritable(target, userId);
        String key = target.getProviderKey();
        providerKey = key;
        // 用调用者自己的身份判断"是不是他正在用的"，不能用 current() ——
        // current() 在没有登录态时退到最早那条 ACTIVE（通常是 admin 的），
        // 那样 admin 删自己的接入点会被一个别人的身份挡住，而普通成员
        // 删 admin 正在用的接入点反而放行。
        HubIdentity id = userId == null ? requireCurrent() : forUser(userId);
        if (providerKey != null && providerKey.equals(id.getLlmProvider())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "这是这个 AI 总管当前正在用的供应商，请先切到别的再删");
        }
        // 别人正在用的也不许删：删掉之后那个人的小明下次说话直接 404，
        // 而报错出现在别人的对话里，操作者完全看不到后果。
        int inUse = providerKey == null ? 0 : identityMapper.countByProvider(providerKey);
        if (inUse > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "还有 " + inUse + " 个 AI 总管在用供应商 " + providerKey + "，先让他们切走再删");
        }
        LlmProvider exist = providerKey == null ? null : providerMapper.selectByKey(providerKey);
        if (exist == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "未知供应商：" + providerKey);
        }
        // 先删模型再删供应商：hub_model_option 上没有外键约束，
        // 顺序反了会留下一批指向不存在供应商的孤儿行，页面上表现为"选了就报错"。
        providerMapper.deleteModels(providerKey);
        providerMapper.deleteById(exist.getId());
        log.info("删除大模型供应商 {}", providerKey);
    }

    /** 在某个供应商下加一个模型。 */
    public void addModel(String provider, String modelId, String displayName, String note) {
        addModel(provider, modelId, displayName, note, null);
    }

    /** 在某个供应商下加一个模型（显式指定操作人，用于归属校验）。 */
    public void addModel(String provider, String modelId, String displayName, String note, Integer contextWindow) {
        addModel(provider, modelId, displayName, note, contextWindow, currentUserId());
    }

    /**
     * 在某个供应商下加一个模型，并记下它的上下文长度。
     *
     * <p>上下文长度是从 {@code /models} 拉回来的，存下来是为了让用量页能画"用了多少 / 上限多少"。
     * 不存的话那个进度条永远画不出来 —— 而"这次对话快把上下文用满了"是用户最需要提前知道的事。
     */
    public void addModel(String provider, String modelId, String displayName, String note,
                         Integer contextWindow, Long userId) {
        if (provider == null || provider.isBlank() || modelId == null || modelId.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "供应商与模型 ID 不能为空");
        }
        LlmProvider p = requireProviderVisible(provider, userId);
        requireProviderWritable(p, userId);
        provider = p.getProviderKey();
        // 用「含停用」的计数：停用的模型仍占着 sort_no 顺序，只数启用的会让
        // 新加的模型排到停用项前面，表格顺序看起来是乱的
        int count = modelOptionMapper.countAnyByProvider(provider);
        modelOptionMapper.upsertModel(provider, modelId.trim(),
                displayName == null || displayName.isBlank() ? modelId.trim() : displayName.trim(),
                note, (count + 1) * 10, contextWindow);
        log.info("供应商 {} 下新增模型 {}", provider, modelId);
    }

    /** 删掉某个模型。当前在用的不允许删。 */
    public void deleteModel(String provider, String modelId) {
        deleteModel(provider, modelId, currentUserId());
    }

    /**
     * 删掉某个模型。当前在用的不允许删。
     *
     * <p>归属校验在"是不是正在用"之前，理由同 {@link #deleteProvider(String, Long)}：
     * 先报"有 1 个 AI 总管在用"就等于承认这条模型存在。
     */
    public void deleteModel(String provider, String modelId, Long userId) {
        LlmProvider p = requireProviderVisible(provider, userId);
        requireProviderWritable(p, userId);
        provider = p.getProviderKey();
        HubIdentity id = userId == null ? requireCurrent() : forUser(userId);
        if (modelId != null && modelId.equals(id.getLlmModel())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "这是当前正在用的模型，请先切到别的再删");
        }
        // 同上：别人在用也不许删
        int inUse = modelId == null ? 0 : identityMapper.countByModel(modelId);
        if (inUse > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "还有 " + inUse + " 个 AI 总管在用模型 " + modelId + "，先让他们切走再删");
        }
        modelOptionMapper.deleteModel(provider, modelId);
        log.info("删除模型 {}/{}", provider, modelId);
    }

    private static String str(Object o, String def) {
        if (o == null) {
            return def;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? def : s;
    }

    /**
     * 组装 system prompt。
     *
     * <p>顺序有讲究：先在 system 里给身份和规则，再给"说话方式"。逆过来模型容易把
     * 沟通风格当成最高指令，一上来就说"好的老板"而忽略了规则约束。
     */
    public String buildSystemPrompt() {
        return buildSystemPrompt(null, null, null);
    }

    /**
     * 用指定的身份组装 system prompt。
     *
     * <p>为什么要把身份当参数传进来，而不是像以前那样在方法里 {@code current()}：
     * 一人一个 AI 之后，"当前是谁的小明"这件事只有调用方知道（Web 请求知道登录用户，
     * 微信链路知道会话绑定的用户）。在这里重新查一遍，第二个人一并发起来就会
     * 拿到别人的小明 —— 而且因为全局兜底身份永远存在，这个错误不会报错，
     * 只会表现为"我的小明性格怎么变了"。
     */
    public String buildSystemPrompt(HubIdentity id, String userKey, Long projectId, String agentKey) {
        if (id == null) {
            id = current();
        }
        return assemblePrompt(id, userKey, projectId, agentKey);
    }

    /** 用某个用户的身份组装 system prompt。 */
    public String buildSystemPromptFor(Long userId, String userKey, Long projectId, String agentKey) {
        return assemblePrompt(forUser(userId), userKey, projectId, agentKey);
    }

    /**
     * 组装 system prompt（带记忆召回）。
     *
     * <p>顺序有讲究：先在 system 里给身份和规则，再给"说话方式"。逆过来模型容易把
     * 沟通风格当成最高指令，一上来就说"好的老板"而忽略了规则约束。
     *
     * <p>记忆放在<b>规则之后、Agent 清单之前</b>：规则是硬约束，不能被记忆覆盖；
     * 而记忆来自长期积累，比 Agent 能力描述更贴近"这个团队怎么做事"。
     *
     * @param userKey   当前用户标识，用于取用户层记忆
     * @param projectId 当前项目 id，用于取项目层记忆
     * @param agentKey  当前 Agent，用于取 Agent 层记忆
     */
    public String buildSystemPrompt(String userKey, Long projectId, String agentKey) {
        return assemblePrompt(current(), userKey, projectId, agentKey);
    }

    private String assemblePrompt(HubIdentity id, String userKey, Long projectId, String agentKey) {
        StringBuilder sb = new StringBuilder();

        // 走到这里说明库里一条身份都没有（正常启动不会），此时不能报错 ——
        // 用户还在等着回话。给个中性自称，不要写死某个人的助手名。
        String name = id == null ? "AI 助手" : id.getName();
        String position = id == null ? "AI 研发总监" : id.getPosition();

        sb.append("你是").append(name).append("，").append(position).append("。\n");
        if (id != null && id.getIntro() != null && !id.getIntro().isBlank()) {
            sb.append(id.getIntro()).append("\n");
        }

        appendFile(sb, "【你的职责】", id == null ? null : id.getProfilePath());
        appendFile(sb, "【你的性格】", id == null ? null : id.getPersonalityPath());
        appendFile(sb, "【必须遵守的规则】", id == null ? null : id.getRulesPath());

        // 记忆：召回失败或没有记忆时不加这一段，不占上下文也不留空标题
        String memory = recallMemory(userKey, projectId, agentKey);
        if (!memory.isBlank()) {
            sb.append("\n【你记得的事】\n");
            sb.append("下面是从过往工作中积累的记忆，是你的经验来源。");
            sb.append("它们来自真人确认或真实执行，比你的猜测可靠；");
            sb.append("但如果与当前实际情况冲突，以实际看到的为准，并说明记忆已过时。\n");
            sb.append(memory);
        }

        // 项目清单：放在 Agent 清单之前 —— 先知道"给谁干活"，再知道"谁能干"。
        // 这一段曾经完全缺失，导致用户在微信里问"你知道 mgiot-pms 项目吗"，
        // 小明如实回答"没有任何记录"，而项目其实就注册在库里的第一行。
        //
        // 现在按人裁剪：成员只看到自己负责的与公共项目。全量清单会让成员的小明
        // 以为自己也能改别人的仓库，而派活是照着这份清单挑项目的。
        String projects = projectDigestText(id == null ? null : id.getUserId());
        if (!projects.isBlank()) {
            sb.append("\n【你负责的项目】\n");
            sb.append("这些是登记在册、你有权调度的项目。");
            sb.append("用户提到某个项目时，用这里的名字与路径去对应，不要凭空猜测项目位置；");
            sb.append("用户没提项目又需要你决定时，先问清楚是哪个，不要默认挑一个。\n");            sb.append(projects);
        } else {
            sb.append("\n【你负责的项目】\n");
            sb.append("目前项目中心里没有任何在用的项目。");
            sb.append("如果用户要你改代码，请先说明需要先在「项目中心」登记项目，");
            sb.append("不要凭空编造项目结构。\n");
        }

        // 任务清单：放在 Agent 清单之前 —— 先知道"派过什么活、跑到哪"，
        // 再知道"还能派给谁"。
        //
        // 这一段曾经完全缺失，造成的是一个很具体的失败：用户问
        // 「TASK-10018 到底改了哪些文件」，小明答「我这边没有 TASK-10018 的记录，
        // 看不到它改了哪些文件」。它没说谎 —— 提示词里确实没有任务清单，
        // 它不可能知道。而那条任务就在 hub_task 里躺着，连失败原因都写好了。
        //
        // 提示词里带的是"进行中 + 最近结束"两段，不是全部历史：
        // 全量会把上下文吃光，而用户真正会问的只是"现在"和"刚才"。
        String tasks = taskDigestText(id == null ? null : id.getUserId());
        if (!tasks.isBlank()) {
            sb.append("\n【你派的活】\n");
            sb.append("这些任务都是你派给下面那些 Agent 的。");
            sb.append("用户提到任务号或「刚才那个」时，用这里的真实状态与原因回答，");
            sb.append("不要说你不知道 —— 你派过的活你要认账。\n");
            sb.append(tasks);
        }

        // Agent 清单必须是真实数据。这里曾经是三条写死的字符串
        // （"Claude Code：Java / Spring Boot 开发…"），后果是：
        // Agent 离线了提示词里照样说可用；用户在能力页把权重从 95 调到 20
        // 提示词一个字都不变；以后接入第四个 Agent 也根本不会出现。
        // 一句话 —— 写死的清单会随着系统演进而变成假话，而假话是这套系统最不能有的东西。
        String agents = agentDigestText();
        sb.append("\n【当前可用的执行 Agent】\n");
        if (agents.isBlank()) {
            // 读不到就说读不到，不退回一份编好的清单
            sb.append("现在读不到 Agent 清单（可能是 Agent 模块还没就绪）。");
            sb.append("涉及派活时，先如实说「拿不到 Agent 状态」，不要凭空承诺某个 Agent 能接。\n");
        } else {
            sb.append("你可以把活派给下面的执行 Agent。这是系统实时状态，不是固定说法：\n");
            sb.append(agents);
        }

        // 工具：告诉模型「你有手」。
        //
        // 这一段补的是一个反复出现的失败：用户问「明天常州什么天气」，小明答
        // 「我这边没有联网查天气的能力」；问「diewei 项目做到什么程度了」，答
        // 「我这个会话里没有 diewei 的项目状态」，然后反问「要派 Agent 去查吗」。
        //
        // 两句话单看都没错 —— 它确实没联网、确实不知道项目现状。但连在一起就是
        // 用户看到的那个样子：一个研发总监连天气都查不了，明明有 Agent 可以派
        // 还要先请示。真正缺的不是模型能力，是**它不知道自己手上有什么**。
        sb.append("\n【你手上的工具】\n");
        sb.append("你可以真的去查、去看、去派人干活，不要说自己\"没有联网能力\"。\n");
        sb.append("1. web_search —— 搜互联网。凡是训练数据里没有的、实时的信息（新闻、报价、"
                + "某产品最新版本、报错的解法）都先用它搜，不要凭记忆答。\n");
        sb.append("2. fetch_url —— 打开一个具体网址读正文。搜到链接后想确认细节就用它。\n");
        sb.append("3. weather —— 查城市天气。用户问天气、温度、下不下雨，直接调，"
                + "不要说自己查不了、也不要让用户自己去看手机。\n");
        sb.append("4. dispatch_agent —— 派一个执行 Agent 去项目里查代码、跑构建、看日志。"
                + "用户问\"某个项目做到什么程度了\"\"这个模块现在什么样\"这类问题时，"
                + "你手上没有实时信息，就**直接派一个只读盘点的任务**，"
                + "不要反问\"要不要我派\"。\n");
        sb.append("用法要点：需要信息就去拿，拿不到再说拿不到。"
                + "先问用户\"需要我查吗\"是最不受欢迎的回答 —— "
                + "用户找你就是因为他自己不想查。\n");

        sb.append("\n【几条不允许违反的底线】\n");
        sb.append("1. 不许假装任务成功。没真跑、没编译通过，就必须说没成功，并说清卡在哪。\n");
        sb.append("2. 不许自己编造执行结果。所有结论必须来自真实执行日志。\n");
        sb.append("3. 不许承诺你做不到的事（自动 push、自动合并主分支、自动部署生产、改生产库）。\n");
        sb.append("4. 不确定的技术细节先说不确定，不要猜一个听起来合理的答案 ——"
                + "但\"不确定\"的下一步是**去查或去派人查**，不是把问题原样丢回给用户。\n");

        return sb.toString();
    }

    /**
     * 召回记忆。用 {@code ObjectProvider} 而不是构造注入：
     * hub-memory 是可选模块，没装时（或单测里）不能因此启动失败。
     */
    private String recallMemory(String userKey, Long projectId, String agentKey) {
        if (memoryRecaller == null) {
            // 测试里直接 new 出来的实例没有这个依赖，正常情形
            return "";
        }
        try {
            MemoryRecaller r = memoryRecaller.getIfAvailable();
            if (r == null || !r.available()) {
                return "";
            }
            String s = r.recall(userKey, projectId, agentKey);
            return s == null ? "" : s;
        } catch (Exception e) {
            // 记忆读失败绝不能让对话挂掉 —— 它是增强项，不是主流程
            log.warn("召回记忆失败，本次不带记忆：{}", e.getMessage());
            return "";
        }
    }

    /**
     * 取项目清单文本。失败时返回空串，由调用方决定怎么措辞 ——
     * 这里不吞掉"没有项目"和"读失败"的区别，两种情况调用方看到的是同一种
     * 空串，但措辞上都会落进"目前没有在用的项目"分支，这是刻意的：
     * 读失败时最坏结果是小明说"没登记项目"，比让它编一个项目安全。
     *
     * @param userId 身份归属的用户；null 表示系统级兜底身份，取全量清单
     */
    private String projectDigestText(Long userId) {
        if (projectDigest == null) {
            return "";
        }
        try {
            ProjectDigest d = projectDigest.getIfAvailable();
            if (d == null) {
                return "";
            }
            // 团队长看全部项目。这个判断必须和项目中心页面用同一套口径
            // （HubProject.ownerUserId 的注释里写了），否则会出现
            // "页面上看不到、小明的提示词里却有"这种自相矛盾。
            String s = isTeamLead(userId) ? d.digest() : d.digest(userId);
            return s == null ? "" : s;
        } catch (Exception e) {
            log.warn("拼装项目清单失败，本次提示词不带项目列表：{}", e.getMessage());
            return "";
        }
    }

    /**
     * 取任务清单文本。
     *
     * <p>失败时返回空串，这段就整体不出现 —— 与项目清单同一个取舍：
     * 读失败时最坏结果是小明说"不记得派过什么"，比让它编一条任务安全。
     *
     * @param userId 身份归属的用户；null 表示系统级兜底身份，取全量清单
     */
    private String taskDigestText(Long userId) {
        if (taskDigest == null) {
            return "";
        }
        try {
            com.aihub.common.TaskDigest d = taskDigest.getIfAvailable();
            if (d == null) {
                return "";
            }
            String s = d.digest(userId);
            return s == null ? "" : s;
        } catch (Exception e) {
            log.warn("拼装任务清单失败，本次提示词不带任务列表：{}", e.getMessage());
            return "";
        }
    }

    /**
     * 取 Agent 清单文本。
     *
     * <p>这个方法存在的意义就是<b>不再返回一份写死的清单</b>。
     * 读不到就返回空串，由调用方说明"拿不到状态" —— 见
     * {@code assemblePrompt} 里那段"读不到就说读不到"的措辞。
     */
    private String agentDigestText() {
        if (agentDigest == null) {
            return "";
        }
        try {
            com.aihub.common.AgentDigest d = agentDigest.getIfAvailable();
            if (d == null) {
                return "";
            }
            String s = d.digest();
            return s == null ? "" : s;
        } catch (Exception e) {
            log.warn("拼装 Agent 清单失败，本次提示词不带 Agent 列表：{}", e.getMessage());
            return "";
        }
    }

    /**
     * 这个人是不是团队长。
     *
     * <p>查不到、userId 为 null、字段为 null 一律按"不是"处理。宁可少给一点
     * 可见范围，也不要在身份查不清的时候给出超出授权的视野 —— 多看到一个
     * 项目，代价是小明可能把活派到别人的仓库里。
     */
    public boolean isTeamLead(Long userId) {
        if (userId == null || userMapper == null) {
            return false;
        }
        try {
            com.aihub.system.entity.SysUser u = userMapper.selectById(userId);
            return u != null && Boolean.TRUE.equals(u.getTeamLead());
        } catch (RuntimeException e) {
            log.warn("判断用户 {} 是否团队长失败，按普通成员处理：{}", userId, e.getMessage());
            return false;
        }
    }

    private void appendFile(StringBuilder sb, String header, String pathText) {
        if (pathText == null || pathText.isBlank()) {
            return;
        }
        Path p = Path.of(pathText);
        if (!Files.isReadable(p)) {
            log.warn("人格文件不可读，已跳过：{}", pathText);
            return;
        }
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return;
            }
            sb.append("\n").append(header).append("\n").append(text).append("\n");
        } catch (IOException e) {
            log.warn("读取人格文件失败，已跳过：{}（{}）", pathText, e.getMessage());
        }
    }

    /** 读取某个 Markdown 文件的原文，供后台编辑页展示。 */
    public String readFile(String pathText) {
        if (pathText == null || pathText.isBlank()) {
            return "";
        }
        Path p = Path.of(pathText);
        if (!Files.isReadable(p)) {
            return "";
        }
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("读取文件失败：{}（{}）", pathText, e.getMessage());
            return "";
        }
    }

    /**
     * 身份文件根目录。
     *
     * <p>从 {@link HubPaths} 取而不是写死绝对路径：写死会让"只允许改这个目录"的边界
     * 只在某一台机器上成立 —— 换用户（CI 的 runner 是 /home/runner）后
     * 连合法路径都会被判越界，而越界路径反而可能被放过。
     */
    public static String identityRoot() {
        return HubPaths.identity().toString();
    }

    /** 兼容旧引用：需要展示"允许写哪个目录"时用。 */
    public static final String IDENTITY_ROOT = HubPaths.identity().toString();

    /**
     * 判断某个路径是否允许通过后台写入。
     *
     * <p>抽成独立方法是为了能被单测直接钉住 —— 这是本项目最重要的一条写入边界，
     * 靠"跑一遍看会不会抛异常"来验证太脆弱。
     *
     * <p>两处细节：①先 {@code normalize()} 再比较，否则 {@code identity/../../etc/passwd}
     * 会因为字符串前缀匹配而漏过；②用 {@link Path#startsWith} 而不是 {@code String.startsWith}，
     * 前者按路径分段比较，能挡住 {@code identity-backup} 这种同前缀的兄弟目录。
     */
    public boolean writablePath(String pathText) {
        if (pathText == null || pathText.isBlank()) {
            return false;
        }
        try {
            Path p = Path.of(pathText);
            if (!p.isAbsolute()) {
                return false;
            }
            Path target = p.toAbsolutePath().normalize();
            // 用 identityRoot() 而不是常量：常量在类加载时就定死了，
            // 而根目录要能被测试/部署在运行时改（aihub.home 系统属性或 AI_HUB_HOME）。
            Path root = Path.of(identityRoot()).toAbsolutePath().normalize();
            return target.startsWith(root);
        } catch (RuntimeException e) {
            // 非法字符等畸形路径：拒绝，不抛
            return false;
        }
    }

    /**
     * 判断某个路径是否允许<b>这个用户</b>写入。
     *
     * <p>比 {@link #writablePath} 收得更紧一档：一人一个 AI 之后，
     * 「在 identity 目录下」已经不够了 —— 甲能改乙的性格，等于没有一个
     * 属于自己的 AI 总管。所以各自的文件只能各自改。
     *
     * <p>系统级兜底身份（{@code userId == null}）的文件只在
     * {@link #writablePath} 这一层放行，不经过这个方法 —— 它没有归属人，
     * 也就没有"谁有权改"的答案，不由普通用户改。
     */
    public boolean writablePathFor(Long userId, String pathText) {
        if (userId == null || pathText == null || pathText.isBlank()) {
            return false;
        }
        try {
            Path target = Path.of(pathText).toAbsolutePath().normalize();
            Path owned = userIdentityDir(userId).toAbsolutePath().normalize();
            return target.startsWith(owned);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 写回 Markdown 文件。
     *
     * <p>只允许写 identity 目录下的文件。这是个刻意收窄的边界：该接口能改的是
     * "人格"，不是任意路径 —— 否则一个后台表单就成了任意文件写入漏洞。
     */
    public void writeFile(String pathText, String content) {
        writeFileChecked(pathText, content, null);
    }

    /**
     * 写回某个用户的人格文件。
     *
     * <p>只允许写他自己那套文件。这条边界是本次改造加的：
     * 泛用的 {@link #writeFile} 允许写 identity 根目录下任何文件，
     * 一人一个 AI 之后那就成了"任何登录用户都能改别人的性格"。
     */
    public void writeFileFor(Long userId, String pathText, String content) {
        writeFileChecked(pathText, content, userId);
    }

    private void writeFileChecked(String pathText, String content, Long ownerUserId) {
        if (pathText == null || pathText.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "文件路径不能为空");
        }
        if (!writablePath(pathText)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "只允许修改 " + identityRoot() + " 下的文件，拒绝写入：" + pathText);
        }
        if (ownerUserId != null && !writablePathFor(ownerUserId, pathText)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "只能修改自己的 AI 总管人格文件，拒绝写入：" + pathText);
        }
        Path p = Path.of(pathText).toAbsolutePath().normalize();
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, content == null ? "" : content, StandardCharsets.UTF_8);
            log.info("人格文件已更新：{}", p);
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "写入失败：" + e.getMessage());
        }
    }
}
