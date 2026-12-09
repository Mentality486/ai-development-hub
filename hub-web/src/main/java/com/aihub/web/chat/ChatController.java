package com.aihub.web.chat;

import com.aihub.channel.service.ChannelIdentityService;
import com.aihub.common.R;
import com.aihub.system.entity.HubIdentity;
import com.aihub.system.identity.IdentityService;
import com.aihub.system.llm.CommandService;
import com.aihub.system.llm.GatewayHistory;
import com.aihub.system.llm.LlmClient;
import com.aihub.web.security.WhoAmI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 小明对外的两个门：
 * <ol>
 *   <li>{@code /api/chat/*} —— Web 后台里跟小明对话（流式）</li>
 *   <li>{@code /v1/chat/completions} —— OpenAI 兼容入口，供 WeClaw 这类网关直接接，
 *       是第六阶段微信接入的落点。现在先把通路建好并测通，将来只换调用方。</li>
 * </ol>
 *
 * <p>为什么 OpenAI 兼容接口要单独做而不复用 /api/chat：
 * 请求/响应格式是外部约定的（{@code choices[0].message.content}、SSE 的
 * {@code data: {...}}），不能掺入自家 {@code R<T>} 包装，否则第三方网关解析不了。
 */
@RestController
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final CommandService commandService;
    private final IdentityService identityService;
    /** 渠道身份解析：微信 HTTP 模式不带发送者标识，会话归属由它决定。 */
    private final ChannelIdentityService channelIdentityService;
    /** 微信入站链路：落库 + 总指挥 + 回推，/v1 非流式走它。 */
    private final com.aihub.channel.service.WeChatInboundService weChatInboundService;
    /** 用量读数：/v1 响应里的 usage 字段从这里取实测值，而不是写死 0。 */
    private final com.aihub.system.llm.LlmUsageRecorder usageRecorder;
    /** 对话落库与回读：历史接口从这里取，和对话写入用的是同一份数据。 */
    private final com.aihub.system.conversation.ConversationService conversationService;

    /** 拉取模型清单（打 {@code GET /models}）。 */
    private final com.aihub.system.llm.ModelCatalog modelCatalog;

    /** 接入点的"试一试"与密钥清除。 */
    private final com.aihub.system.llm.ProviderAdminService providerAdminService;

    /**
     * 网关口令代表谁。
     *
     * <p>{@code /v1/chat/completions} 走共享口令、没有登录态，身份只能来自
     * 部署配置 {@code HUB_GATEWAY_USER}，不能来自请求体 —— 详见该类注释。
     */
    private final GatewayIdentity gatewayIdentity;

    /**
     * 网关口令校验器。
     *
     * <p>放在字段上而不是每次读环境变量：{@code System.getenv} 每次调用都要
     * 复制一份环境块，而这里每条网关消息都要验一次。
     */
    private final GatewayToken gatewayToken;

    /** 流式对话用独立线程池：不能占用 Tomcat 的工作线程，否则并发几个对话就把容器打满。 */
    private final ExecutorService streamExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "llm-stream");
        t.setDaemon(true);
        return t;
    });

    public ChatController(CommandService commandService, IdentityService identityService,
                          ChannelIdentityService channelIdentityService,
                          com.aihub.channel.service.WeChatInboundService weChatInboundService,
                          com.aihub.system.llm.LlmUsageRecorder usageRecorder,
                          com.aihub.system.conversation.ConversationService conversationService,
                          com.aihub.system.llm.ModelCatalog modelCatalog,
                          com.aihub.system.llm.ProviderAdminService providerAdminService,
                          GatewayIdentity gatewayIdentity,
                          GatewayToken gatewayToken) {
        this.commandService = commandService;
        this.identityService = identityService;
        this.channelIdentityService = channelIdentityService;
        this.weChatInboundService = weChatInboundService;
        this.usageRecorder = usageRecorder;
        this.conversationService = conversationService;
        this.modelCatalog = modelCatalog;
        this.providerAdminService = providerAdminService;
        this.gatewayIdentity = gatewayIdentity;
        this.gatewayToken = gatewayToken;
    }

    /**
     * 取该会话最近一次调用的实测用量，拼成 OpenAI 规范的 usage 对象。
     *
     * <p>取不到就回 0：这是"没记录到"，不是"没花钱"，但没有实测值时
     * 编一个数字更糟 —— 调用方按它计费，编的数字会让账目彻底对不上。
     */
    private Map<String, Object> usageOf(String sessionKey) {
        Map<String, Object> u = new LinkedHashMap<>();
        // 优先用内存里这次调用的实测结果。查库不行：落库和读库是两件事，
        // 这一行代码执行时那条 usage 记录可能还没写完。
        com.aihub.system.llm.LlmClient.Result last = usageRecorder.lastResult(sessionKey);
        if (last != null) {
            u.put("prompt_tokens", last.promptTokens());
            u.put("completion_tokens", last.completionTokens());
            u.put("total_tokens", last.totalTokens());
            u.put("cached_tokens", last.cachedTokens());
            u.put("context_window", usageRecorder.sessionContext(sessionKey).get("contextWindow"));
            return u;
        }
        Map<String, Object> ctx = usageRecorder.sessionContext(sessionKey);
        Object pt = ctx.getOrDefault("promptTokens", 0);
        long prompt = pt instanceof Number n ? n.longValue() : 0L;
        u.put("prompt_tokens", prompt);
        u.put("completion_tokens", 0);
        u.put("total_tokens", prompt);
        u.put("context_window", ctx.get("contextWindow"));
        return u;
    }

    /**
     * 微信渠道标识。
     *
     * <p>目前只有一条微信渠道（单账号自用），所以写死 {@code wechat}。
     * 将来接第二个微信号时，这里要改成按请求头或配置区分 —— 但那时更需要的是
     * 让 WeClaw 传发送者标识（见 docs/WeClaw协议核实报告.md 的方案 D）。
     */
    private static String wechatChannelKey() {
        return "wechat";
    }

    // ===================== Web 后台：小明的对话界面 =====================

    /**
     * 当前登录用户自己的 AI 身份信息 + 可切换的模型清单。
     *
     * <p>从 V19 起这里是<b>按登录人</b>取的：每个人看到的是自己的小明。
     * 第一次打开时自动建一个（模板沿用系统兜底身份的人格文件内容），
     * 用户立刻就能改职责、性格、规则。
     */
    @GetMapping("/api/identity")
    public R<Map<String, Object>> identity() {
        HubIdentity id = identityService.forUser(WhoAmI.userId());
        Map<String, Object> m = new LinkedHashMap<>();
        if (id == null) {
            m.put("initialized", false);
            return R.ok(m);
        }
        m.put("initialized", true);
        m.put("id", id.getId());
        m.put("employeeNo", id.getEmployeeNo());
        m.put("name", id.getName());
        m.put("position", id.getPosition());
        m.put("avatar", id.getAvatar());
        m.put("intro", id.getIntro());
        m.put("channelIdentity", id.getChannelIdentity());
        m.put("llmProvider", id.getLlmProvider());
        m.put("llmModel", id.getLlmModel());
        m.put("status", id.getStatus());
        // 是不是"自己的"：false 表示当前没登录、看到的是系统兜底身份，
        // 前端据此隐藏编辑按钮 —— 否则改了也存不进去（会被 writablePathFor 拒掉），
        // 只在保存时才报错对用户太不友好。
        m.put("owned", id.getUserId() != null);
        // 人格文件的路径与内容一起给，前端既能显示"从哪个文件加载"也能直接编辑
        Map<String, Object> files = new LinkedHashMap<>();
        putFile(files, "profile", id.getProfilePath());
        putFile(files, "personality", id.getPersonalityPath());
        putFile(files, "rules", id.getRulesPath());
        m.put("files", files);
        m.put("systemPrompt", identityService.buildSystemPrompt(id, WhoAmI.username(), null, null));
        return R.ok(m);
    }

    /**
     * 给自己的 AI 总管改名。
     *
     * <p>名字不是装饰：它进 system prompt 的第一句（"你是X，AI 研发总监。"），
     * 也出现在微信回话、审批单、任务日志里。所以改名要连人格文件里的自称一起改
     * —— 只改库里的字段，模型下一句话就会照着文件里的旧名字自称。
     *
     * <p>只改自己的：{@code userId} 一律从登录态取，不接受请求体里的 id。
     * 兜底身份（不属于任何账号）也不许改 —— 它没有"谁有权改"的答案。
     */
    @PostMapping("/api/identity/name")
    public R<Map<String, Object>> rename(@RequestBody Map<String, String> body) {
        HubIdentity id = identityService.renameFor(WhoAmI.userId(), body.get("name"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", id.getName());
        m.put("intro", id.getIntro());
        return R.ok(m);
    }

    private void putFile(Map<String, Object> target, String key, String path) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", path);
        String content = identityService.readFile(path);
        f.put("exists", !content.isEmpty());
        f.put("content", content);
        target.put(key, f);
    }

    /** 切换小明用的大模型。 */
    @PostMapping("/api/identity/model")
    public R<Map<String, Object>> switchModel(@RequestBody Map<String, String> body) {
        HubIdentity id = identityService.switchModelFor(WhoAmI.userId(), body.get("model"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("llmProvider", id.getLlmProvider());
        m.put("llmModel", id.getLlmModel());
        return R.ok(m);
    }

    /** 可选模型清单。 */
    @GetMapping("/api/identity/models")
    public R<Map<String, Object>> models() {
        return R.ok(identityService.modelOptionsFor(WhoAmI.userId()));
    }

    // ===================== 大模型供应商切换 =====================

    /**
     * 全部可用的供应商接入点。
     *
     * <p>只报"密钥在不在"（{@code keyPresent}），绝不回显密钥本身 —— 页面是给浏览器看的，
     * 内容会进浏览器缓存、进开发者的截图、进屏幕录制。
     */
    @GetMapping("/api/identity/providers")
    public R<Map<String, Object>> providers() {
        HubIdentity id = identityService.forUser(WhoAmI.userId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", identityService.providerOptionsFor(WhoAmI.userId()));
        m.put("current", id == null ? null : id.getLlmProvider());
        return R.ok(m);
    }

    /**
     * 切换小明用的供应商。
     *
     * <p>切完会自动落到该供应商下的第一个模型，并把结果回给前端 ——
     * 前端不需要再发一次"切模型"，少一步就少一个出错的地方。
     */
    @PostMapping("/api/identity/provider")
    public R<Map<String, Object>> switchProvider(@RequestBody Map<String, String> body) {
        HubIdentity id = identityService.switchProviderFor(WhoAmI.userId(), body.get("provider"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("llmProvider", id.getLlmProvider());
        m.put("llmModel", id.getLlmModel());
        return R.ok(m);
    }

    /** 新增或修改一个供应商接入点。密钥可以在这里传（加密入库），也可以只传环境变量名。 */
    @PostMapping("/api/identity/providers")
    public R<Void> saveProvider(@RequestBody Map<String, Object> body) {
        // 带上登录用户与团队长身份：接入点默认建成这个人私有的，
        // 只有团队长能把它建成/改成团队公用（见 IdentityService.saveProvider 的 javadoc）。
        Long uid = WhoAmI.userId();
        identityService.saveProvider(body, uid, identityService.isTeamLead(uid));
        return R.ok(null, "已保存");
    }

    /**
     * 全部可选供应商预设。
     *
     * <p>只是「帮你把 base_url 填对」的助手：这些接入点全是 OpenAI 兼容协议，
     * 唯一的差异是版本段（{@code /v1}、智谱的 {@code /v4}、通义的 {@code /compatible-mode/v1}）。
     * 让人凭记忆拼这一个字符串，拼错的后果是 404，而 404 看起来就像"这家服务不通"。
     */
    @GetMapping("/api/identity/provider-presets")
    public R<java.util.List<Map<String, Object>>> providerPresets() {
        return R.ok(identityService.providerPresets());
    }

    /**
     * 拉取某个接入点支持的模型清单 —— 不需要先保存。
     *
     * <p>放在"不写库"的位置是刻意的：用户在弹窗里填了 key 想先看看有哪些模型，
     * 此时配置还不完整（没显示名、没确认地址）。先存再拉会留下一堆半成品接入点。
     *
     * <p>顺带的收益：拉清单要带密钥，所以这一步同时验证了 key 有没有效。
     * 填错在拉取时就报 401，而不是等到第一次对话。
     *
     * <p>{@code apiKey} 为空时，如果这个供应商已经在库里而且有密钥，就用库里的 ——
     * 「我只想看看这个已有接入点下有哪些模型」是常见操作，不该逼人再输一遍 key。
     */
    @PostMapping("/api/identity/providers/discover")
    public R<Map<String, Object>> discoverModels(@RequestBody Map<String, String> body) {
        String provider = body.get("provider");
        String baseUrl = body.get("baseUrl");
        String apiKey = body.get("apiKey");
        String prefix = body.get("modelPrefix");

        com.aihub.system.entity.LlmProvider exist =
                provider == null || provider.isBlank() ? null : providerAdminService.providerByKey(provider);
        if (exist != null && !identityService.canUseProvider(exist, WhoAmI.userId())) {
            // 别人的私有接入点：当作不存在，而且不能借"从库里补 key"这条路
            // 把别人的密钥拿去发请求 —— 那就是替人花钱。
            throw new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.NOT_FOUND,
                    "没有这个接入点：" + provider);
        }
        if (exist != null) {
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = exist.getBaseUrl();
            }
            if (prefix == null || prefix.isBlank()) {
                prefix = exist.getModelPrefix();
            }
            if (apiKey == null || apiKey.isBlank()) {
                com.aihub.system.llm.ProviderKeys.KeyInfo info =
                        com.aihub.system.llm.ProviderKeys.resolve(exist);
                apiKey = info.key();
            }
        } else if (provider != null && !provider.isBlank()) {
            // 选了预设但还没保存过：地址从预设里取。
            //
            // 不这么做的话，"选智谱 → 粘 key → 拉模型"这个最自然的顺序会报
            // "接口地址不能为空" —— 用户会以为自己漏填了什么，其实预设里明明有地址。
            com.aihub.system.llm.ProviderPreset.Preset p =
                    com.aihub.system.llm.ProviderPreset.get(provider);
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = p == null ? null : p.baseUrl();
                if (baseUrl == null || baseUrl.isBlank()) {
                    throw new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.PARAM_INVALID,
                            "「" + provider + "」是自定义接入点，还没有接口地址。先把地址填上再拉模型。");
                }
            }
        }
        // 密钥缺失单独说清楚：它是"选好预设只差一步"的场景里唯一真正缺的东西，
        // 混进"地址不能为空"里会把人引到错误的方向去找问题。
        if (apiKey == null || apiKey.isBlank()) {
            throw new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.PARAM_INVALID,
                    "还没有填 API Key，拉不到模型清单。Key 用来向对方证明你是谁，没它连清单都读不了。");
        }
        java.util.List<Map<String, Object>> list = modelCatalog.discover(baseUrl, apiKey, prefix);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", list);
        m.put("count", list.size());
        return R.ok(m);
    }

    /** 某个供应商下的全部模型（含已停用的）。私有接入点只有主人与团队长看得到。 */
    @GetMapping("/api/identity/providers/{provider}/models")
    public R<java.util.List<Map<String, Object>>> providerModels(@PathVariable String provider) {
        return R.ok(identityService.modelsOf(provider, WhoAmI.userId()));
    }

    /** 启停一个模型。可逆操作，比删掉再重填更常用。 */
    @PostMapping("/api/identity/models/enabled")
    public R<Void> setModelEnabled(@RequestBody Map<String, Object> body) {
        String provider = body.get("provider") == null ? null : String.valueOf(body.get("provider"));
        String modelId = body.get("modelId") == null ? null : String.valueOf(body.get("modelId"));
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"))
                || "true".equalsIgnoreCase(String.valueOf(body.get("enabled")));
        identityService.setModelEnabled(provider, modelId, enabled, WhoAmI.userId());
        return R.ok(null, enabled ? "已启用" : "已停用");
    }

    /**
     * 用指定的接入点做一次连通性测试，只试不存。
     *
     * <p>与 {@code /api/identity/self-test} 的区别：那个测的是"当前身份配的那套"，
     * 这个测的是"弹窗里刚填的这套"。填完 key 想先确认能用再保存，需要的是后者。
     */
    @PostMapping("/api/identity/providers/test")
    public R<Map<String, Object>> testProvider(@RequestBody Map<String, String> body) {
        String provider = body.get("provider");
        // 只传 provider（不传地址/key）时，后端会拿库里的配置去测 —— 那条路径
        // 等于"用别人的 key 发一次真实请求"，必须先确认这条接入点他看得到。
        if (provider != null && !provider.isBlank()) {
            com.aihub.system.entity.LlmProvider p = providerAdminService.providerByKey(provider);
            if (p != null && !identityService.canUseProvider(p, WhoAmI.userId())) {
                throw new com.aihub.common.BusinessException(com.aihub.common.ErrorCode.NOT_FOUND,
                        "没有这个接入点：" + provider);
            }
        }
        return R.ok(providerAdminService.testConnection(
                provider, body.get("baseUrl"),
                body.get("apiKey"), body.get("modelId"), body.get("modelPrefix")));
    }

    /**
     * 清掉这个接入点在页面上填的 key，回落到 {@code deploy/.env} 那条路。
     *
     * <p>单独一个端点：清空密钥是有风险的动作（清完这个接入点就坏了），
     * 值得一个明确入口和一句明确的回执，而不是混在"保存"里靠传空串表达。
     */
    @DeleteMapping("/api/identity/providers/{provider}/key")
    public R<Void> forgetKey(@PathVariable String provider) {
        // 清 key 不改其余字段，但它照样是"改这条接入点"，归属校验不能省。
        identityService.assertProviderWritable(provider, WhoAmI.userId());
        return R.ok(null, providerAdminService.forgetKey(provider));
    }

    @DeleteMapping("/api/identity/providers/{provider}")
    public R<Void> deleteProvider(@PathVariable String provider) {
        identityService.deleteProvider(provider, WhoAmI.userId());
        return R.ok(null, "已删除");
    }

    /** 在某个供应商下加模型。 */
    @PostMapping("/api/identity/models")
    public R<Void> addModel(@RequestBody Map<String, String> body) {
        identityService.addModel(body.get("provider"), body.get("modelId"),
                body.get("displayName"), body.get("note"), null, WhoAmI.userId());
        return R.ok(null, "已添加");
    }

    @DeleteMapping("/api/identity/models")
    public R<Void> deleteModel(@RequestParam String provider, @RequestParam String modelId) {
        identityService.deleteModel(provider, modelId, WhoAmI.userId());
        return R.ok(null, "已删除");
    }

    /**
     * 小明的连通性自检。用户点了"测试"要能立刻知道是通还是不通、不通卡在哪。
     */
    @PostMapping("/api/identity/self-test")
    public R<Map<String, Object>> selfTest() {
        return R.ok(commandService.selfTestFor(WhoAmI.userId()));
    }

    /**
     * 重新开始：关掉当前这段对话，下一句话自动开新的。
     *
     * <p><b>为什么必须有这个接口</b>：前端原来的「重新开始」只做了
     * {@code messages.value = []} —— 清了界面，后端历史一个字没动。
     * 用户以为自己从头开始了，接着问「我们刚才说到哪」，小明照样答得出来。
     * 界面上的状态和真实状态不一致，是这个按钮最坏的一种失败方式。
     *
     * <p><b>为什么不删历史</b>：置 CLOSED 保留消息。"上周那件事怎么说的"
     * 是有价值的记录，删了就查不到了。
     *
     * @return 被关闭的对话条数（0 表示本来就没有活跃对话）
     */
    @PostMapping("/api/chat/reset")
    public R<Map<String, Object>> resetChat(@RequestBody(required = false) Map<String, String> body) {
        String sessionKey = body == null ? null : body.get("sessionKey");
        if (sessionKey == null || sessionKey.isBlank()) {
            sessionKey = "default";
        }
        // 和 /api/chat/stream 用同一套前缀规则，否则清的不是正在用的那段
        Long userId = WhoAmI.userId();
        String scopedKey = userId == null ? sessionKey : "web:" + userId + ":" + sessionKey;
        int closed = commandService.reset(scopedKey);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionKey", scopedKey);
        m.put("closed", closed);
        return R.ok(m, closed > 0 ? "已重新开始" : "本来就是新对话");
    }

    /**
     * 读回这段对话已经说过的话。
     *
     * <p><b>为什么要有这个接口</b>：上下文其实一直在存（{@code hub_conversation}），
     * 模型也一直在接着上文回 —— 缺的是<b>界面回读</b>。前端从不问后端，
     * 一刷新就只剩空白，用户自然以为"没保存上下文"。数据在，只是没显示。
     *
     * <p>返回的顺序是正序（早 → 晚），因为调用方要直接从上往下铺。
     * 界面上"最新在最下面"符合聊天习惯，所以不做倒序 —— 那是前端的排版选择。
     *
     * <p>只读<b>当前活跃</b>的那一段。点过「重新开始」之后，上一段是 CLOSED，
     * 不该再出现在这条时间线上：用户明确表示要从头开始了。
     *
     * @param sessionKey 前端用的短键（如 {@code web-chat}），内部会补用户前缀
     * @param limit      最多取多少条，上限 200（再多一条响应就上兆了）
     */
    @GetMapping("/api/chat/history")
    public R<Map<String, Object>> history(
            @RequestParam(defaultValue = "web-chat") String sessionKey,
            @RequestParam(defaultValue = "60") int limit) {
        Long userId = WhoAmI.userId();
        String scopedKey = userId == null ? sessionKey : "web:" + userId + ":" + sessionKey;
        int size = Math.min(Math.max(limit, 1), 200);

        List<com.aihub.system.conversation.HubConversationMessage> rows =
                conversationService.messagesOfActive(scopedKey, size);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var m : rows) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", m.getId());
            one.put("role", m.getRole());
            one.put("text", m.getContent());
            one.put("imageCount", m.getImageCount());
            one.put("createdAt", m.getCreatedAt());
            items.add(one);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionKey", scopedKey);
        data.put("items", items);
        data.put("count", items.size());
        return R.ok(data);
    }

    /**
     * 保存人格文件。
     *
     * <p>一人一个 AI 之后这里收得更紧：以前只校验"在 identity 目录下"，
     * 那等于任何登录用户都能改别人的性格。现在只允许写<b>自己那套</b>文件。
     */
    @PutMapping("/api/identity/file")
    public R<Void> saveFile(@RequestBody Map<String, String> body) {
        identityService.writeFileFor(WhoAmI.userId(), body.get("path"), body.get("content"));
        return R.ok(null, "已保存");
    }

    /** 意图判定预览。不真正执行，只告诉用户"我理解你要干什么"。 */
    @PostMapping("/api/chat/intent")
    public R<Map<String, Object>> intent(@RequestBody Map<String, String> body) {
        CommandService.IntentResult r = commandService.detectSmart(body.get("text"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("intent", r.intent().name());
        m.put("reason", r.reason());
        m.put("text", r.extracted());
        return R.ok(m);
    }

    /** 流式对话（SSE）。前端 Chat 页用这个。 */
    @PostMapping(value = "/api/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody Map<String, String> body) {
        String text = body.getOrDefault("text", "");
        String sessionKey = body.getOrDefault("sessionKey", "default");
        // 会话键带用户前缀：两个人在同一浏览器里先后登录时，前端传的 sessionKey
        // 可能还是默认值 "default"，那份历史会被第二个人接着用 —— 而历史里
        // 可能正写着上一个人交代的事。前缀让会话天然按人分开。
        final Long userId = WhoAmI.userId();
        final String scopedKey = userId == null ? sessionKey : "web:" + userId + ":" + sessionKey;
        final String userKey = WhoAmI.username();

        // 0L 表示不超时。对话可能因为长上下文慢一点，但不能让连接提前断。
        SseEmitter emitter = new SseEmitter(0L);
        streamExecutor.submit(() -> {
            try {
                emitter.send(SseEmitter.event().name("START").data(Map.of("sessionKey", scopedKey)));
                commandService.chatFor(userId, scopedKey, userKey, null, null, text, delta ->
                        sendQuietly(emitter, "DELTA", Map.of("text", delta)));
                emitter.send(SseEmitter.event().name("DONE").data(Map.of("ok", true)));
                emitter.complete();
            } catch (Exception e) {
                log.warn("流式对话失败：{}", e.getMessage());
                sendQuietly(emitter, "ERROR", Map.of("message", String.valueOf(e.getMessage())));
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    private void sendQuietly(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException e) {
            // 客户端断开是常态（用户切页面/关窗口），不值得打堆栈
            log.debug("SSE 推送失败（客户端可能已断开）：{}", e.getMessage());
        }
    }

    // ===================== OpenAI 兼容入口（WeClaw / 第三方网关） =====================

    /**
     * {@code POST /v1/chat/completions}。
     *
     * <p>支持 stream 与非 stream，响应严格遵循 OpenAI 格式。
     * 会话隔离靠 {@code user} 字段（WeClaw 会把发送者标识放这里）；
     * 没带就落到 {@code "anonymous"}，绝不让所有用户共用同一个上下文。
     */
    @PostMapping(value = "/v1/chat/completions", produces = MediaType.APPLICATION_JSON_VALUE)
    public Object completions(@RequestBody Map<String, Object> body,
                              @RequestHeader(value = "X-Hub-Token", required = false) String hubToken,
                              @RequestHeader(value = "Authorization", required = false) String authorization,
                              HttpServletResponse response) {
        // 鉴权：优先走 Spring Security 的 JWT（/v1 不在 permitAll 里），
        // 另外给网关留一个共享口令的入口，因为网关通常不具备拿 JWT 的能力。
        //
        // 口令接受两种携带方式：X-Hub-Token 与 Authorization: Bearer。
        // 后者是 WeClaw 的 HTTP agent 天然会发的（它把配置里的 api_key 放 Bearer 里），
        // 只认前者会逼着用户改网关配置，白白多一个出错点。
        //
        // 【2026-12-07】改成"没配也拒绝"的 fail-closed，并把单值比较换成
        // GatewayToken（定长比较 + 支持同时接受两把口令以轮换）。
        //
        // 修复前是 if (配了) 才校验 —— 也就是说忘了配等于完全敞开。而这个接口
        // 能指挥本地 Agent 干活、还能把改动合并回主干，是最不该敞开的一个。
        // 现在没有任何口令就一律 401，宁可让部署方多配一行，也不留这个后门。
        String provided = GatewayToken.extract(hubToken, authorization);
        if (!gatewayToken.verify(provided)) {
            if (!gatewayToken.configured()) {
                log.warn("收到了 /v1 请求，但服务端没有配置 {}，已拒绝。"
                        + "在 deploy/.env 里配一个再重启服务即可。", GatewayToken.ENV_TOKEN);
            } else {
                log.warn("OpenAI 兼容接口拒绝了未携带正确网关口令的请求");
            }
            return gatewayError(response, HttpStatus.UNAUTHORIZED, "unauthorized",
                    "invalid_request_error", "网关口令缺失或错误");
        }

        String model = str(body.get("model"), "xiaoming");
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        // 会话隔离靠 body.user —— 但**WeClaw 的 HTTP 模式根本不发这个字段**。
        //
        // 这条注释曾经写着"WeClaw 会把发送者标识放这里"，那是错的。核实源码
        // （agent/http_agent.go 的 Chat()）后确认：它只发 {"model", "messages"}，
        // 本地的 conversationID 不会出现在请求体里。
        //
        // 所以这里的 user 只对"自己写的调用方"有用；微信那边永远是 anonymous。
        // 真正的会话隔离与身份推断由 ChannelIdentityService 负责，它会把
        // "身份是推断出来的"这个事实记录到 hub_channel_session.identity_source。
        // 详见 docs/WeClaw协议核实报告.md。
        //
        // 【2026-12-04 修改】body.user 不再参与身份判定。
        //
        // 原来它被直接当成记忆的 userKey 用。这条接口走的是共享口令，没有登录态，
        // 于是"我是谁"完全由调用方自己填 —— 实测填 {"user":"admin"} 就能让 admin
        // 名下 13 条私有记忆全部进提示词（prompt_tokens 3468，命中数逐条 +1），
        // 而且自动记忆还会把调用方说的话写进 admin 的 scope_key。读得到、也写得进，
        // 事后在记忆列表里完全分不清哪条是自己说的。
        //
        // 现在身份只能来自部署时的配置 HUB_GATEWAY_USER（见 GatewayIdentity）：
        // 配了，这把令牌就代表那个人；没配，这把令牌没有个人记忆。
        String claimedUser = str(body.get("user"), "anonymous");
        var boundUser = gatewayIdentity.boundUser();
        Long gatewayUserId = boundUser == null ? null : boundUser.getId();
        String gatewayUserKey = boundUser == null ? null : boundUser.getUsername();
        List<Map<String, Object>> rawMessages = castMessages(body.get("messages"));

        // 取最后一条 user 消息作为本轮输入。
        //
        // 历史以前是整份丢掉的，理由写着"第三方传来的 messages 数组可能非常长，
        // 直接拼进去会撑爆上下文"。理由本身成立，结论下错了：中枢自己确实有一份
        // 持久化历史（hub_conversation_message），所以正常连续对话并不会断；
        // 但一旦中枢那份是空的 —— 用户刚点了「重新开始」、换了一个 sessionKey、
        // 或者网关那边保留着一段中枢从未见过的对话（我们这条链路是后来才接上的）——
        // 网关手里的历史就是唯一的一份，丢掉它等于把用户前面说的话全删了。
        //
        // 现在的规则：中枢有历史就用自己的，没有才采用网关这份（见 CommandService
        // 的 pickHistory）。两份都用会让同一轮对话各送一遍，模型会问"你为什么重复说"。
        // 采用时必须裁剪：WeClaw 拼进来的 system 是它自己的人格设定，tool 角色没有
        // 配对会直接 400，末尾那条就是本轮输入（下面还会手工拼一次）。
        String lastUser = "";
        for (int i = rawMessages.size() - 1; i >= 0; i--) {
            Map<String, Object> m = rawMessages.get(i);
            if ("user".equals(m.get("role"))) {
                lastUser = str(m.get("content"), "");
                break;
            }
        }
        if (lastUser.isBlank()) {
            return gatewayError(response, HttpStatus.BAD_REQUEST, "no_user_message",
                    "invalid_request_error", "messages 里没有 user 内容");
        }
        // 下面的流式回调里要用，必须是 effectively final
        final String userText = lastUser;
        final List<LlmClient.Msg> gatewayHistory = GatewayHistory.normalize(rawMessages, userText);

        // 会话键：带 user 就用它（自己的调用方），没带就落到渠道的默认会话。
        //
        // 为什么要区分：如果统一用 "openai:anonymous"，那么所有不带 user 的调用方
        // 会共用一个上下文 —— 一旦有第二个人接入，两个人的对话会串在一起，
        // 而页面上看起来一切正常。走渠道服务之后，会话键由渠道+用户派生，
        // 并且身份来源（IDENTIFIED / INFERRED）会被如实记录。
        // 会话键仍然用 body.user —— 它只决定"我们这边的对话存在哪个桶里"，
        // 不参与身份判定，也不影响记忆。故意不改成绑定身份：改了会让所有
        // 未绑定的调用方挤进同一个桶，而它们互相之间本来就分不开（共用一把令牌），
        // 强行合并只会把原本分开的两段上下文搅在一起。
        boolean viaChannel = "anonymous".equals(claimedUser);
        String sessionKey;
        if (!viaChannel) {
            sessionKey = "openai:" + claimedUser;
        } else {
            // 渠道身份解析可能直接拒绝（白名单为空、渠道没配置、发送者被停用）。
            //
            // 【2026-12-09 M7】这段以前是裸调用 resolve(...)，异常直接往外冒，
            // 被 GlobalExceptionHandler 兜成一个 R<T> 体 + HTTP 200。
            // 那个体里没有 choices，WeClaw 解析不出内容 —— 用户看到的
            // 是"消息发出去了但没有回复"，而日志里只有一条"渠道消息被拒"。
            // 现在按 OpenAI 的错误形状回，并带上真实状态码：
            // 任何按状态码判断的调用方都能看出这次没成功。
            com.aihub.channel.service.ChannelIdentityService.Resolved resolved;
            try {
                resolved = channelIdentityService.resolve(wechatChannelKey(), null);
            } catch (com.aihub.common.BusinessException e) {
                log.warn("网关请求没有带 user，渠道身份解析拒绝：{}", e.getMessage());
                return gatewayError(response, HttpStatus.FORBIDDEN, "channel_unauthorized",
                        "invalid_request_error", e.getMessage());
            }
            sessionKey = resolved.session().getSessionKey();
            // 这条日志是"所有不带 user 的调用方共用同一个会话"这个事实的落点。
            // 单账号自用时它是对的（就是那个人）；换第二个人用同一个网关时，
            // 两个人的话会进同一个上下文 —— 这一点必须能在日志里看见，
            // 而不是等发现上下文串了才回头猜。
            log.info("网关请求没有带 user，落到会话 {}（身份={}，解析到的发送者={}）",
                    sessionKey, resolved.session().getIdentitySource(), resolved.externalUserId());
        }
        long now = System.currentTimeMillis()/1000;
        String id = "chatcmpl-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24);

        if (!stream) {
            String reply;
            try {
                if (viaChannel) {
                    // 走微信渠道的完整链路：入站落库 → 总指挥 → 出站落库。
                    //
                    // 早期这里直接调 commandService.chatOnce，结果消息全都不进
                    // hub_message 表 —— 管理页的"消息回放"永远是空的，会话的
                    // messageCount 一直是 0。功能看起来能用（对话确实有回复），
                    // 但审计与排查彻底断链。这是被"消息回放空列表"实测发现的。
                    var handled = weChatInboundService.handle(wechatChannelKey(), null, null, userText,
                            gatewayHistory);
                    reply = handled.reply();
                } else {
                    reply = commandService.chatOnceFor(gatewayUserId, sessionKey, gatewayUserKey, null, null,
                            userText, gatewayHistory);
                }
            } catch (RuntimeException e) {
                log.warn("OpenAI 兼容接口调用失败：{}", e.getMessage());
                return gatewayError(response, HttpStatus.INTERNAL_SERVER_ERROR, "internal_error",
                        "api_error", String.valueOf(e.getMessage()));
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("id", id);
            resp.put("object", "chat.completion");
            resp.put("created", now);
            resp.put("model", model);
            resp.put("choices", List.of(Map.of(
                    "index", 0,
                    "message", Map.of("role", "assistant", "content", reply),
                    "finish_reason", "stop")));
            // 这里以前写死 0/0/0。调用方（WeClaw 之类）会拿它算账，
            // 恒为 0 等于告诉对方"这次没花钱"，而实际每句都在花钱。
            // 改成从用量表取这次会话最近一次的实测值：取不到才回 0。
            resp.put("usage", usageOf(sessionKey));
            return resp;
        }

        // 流式：必须返回 text/event-stream，且 chunk 格式严格符合 OpenAI 规范，
        // 否则 WeClaw 那边解析不出内容，表现是"消息发出去了但没回复"。
        // 流式同理：身份来自令牌绑定，不来自 body.user。
        // 绑定为空时 userKey 为 null，CommandService 那边会自动跳过"沉淀记忆"，
        // 所以这条路径不会写进任何人的个人记忆 —— 正是 B 方案要的效果。
        final Long streamUserId = gatewayUserId;
        final String streamUserKey = gatewayUserKey;
        SseEmitter emitter = new SseEmitter(0L);
        streamExecutor.submit(() -> {
            try {
                commandService.chatFor(streamUserId, sessionKey, streamUserKey, null, null, userText,
                        gatewayHistory, delta -> {
                    Map<String, Object> chunk = new LinkedHashMap<>();
                    chunk.put("id", id);
                    chunk.put("object", "chat.completion.chunk");
                    chunk.put("created", now);
                    chunk.put("model", model);
                    // 注意：这里不能用 Map.of —— 它不接受 null 值，finish_reason 为 null
                    // 时会抛 NullPointerException，表现为"流式对话第一个字就断"。
                    Map<String, Object> choice = new LinkedHashMap<>();
                    choice.put("index", 0);
                    choice.put("delta", Map.of("content", delta));
                    choice.put("finish_reason", null);
                    chunk.put("choices", List.of(choice));
                    try {
                        emitter.send(SseEmitter.event().data(chunk));
                    } catch (IOException | IllegalStateException e) {
                        log.debug("OpenAI 兼容流式推送失败：{}", e.getMessage());
                    }
                });
                // 结束帧：不带 content，finish_reason=stop
                Map<String, Object> last = new LinkedHashMap<>();
                last.put("id", id);
                last.put("object", "chat.completion.chunk");
                last.put("created", now);
                last.put("model", model);
                Map<String, Object> lastChoice = new LinkedHashMap<>();
                lastChoice.put("index", 0);
                lastChoice.put("delta", Map.of());
                lastChoice.put("finish_reason", "stop");
                last.put("choices", List.of(lastChoice));
                emitter.send(SseEmitter.event().data(last));
                emitter.send(SseEmitter.event().data("[DONE]"));
                emitter.complete();
            } catch (Exception e) {
                log.warn("OpenAI 兼容流式对话失败：{}", e.getMessage());
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    /**
     * 统一构造错误响应。
     *
     * <p>修复前这里直接 {@code return Map.of("error", ...)}，Spring 一律按 200 回。
     * 于是"口令错了""消息里没内容""模型调用炸了"三种失败，在调用方看来都是成功，
     * 只有读 body 里那个 error 字段才知道出事。任何按状态码判断的调用方
     * （WeClaw 就是）都会当成正常回复，然后把一句错误提示当成 AI 的回答发出去。
     *
     * <p>错误体保持 OpenAI 的形状 —— 换掉状态码是纠错，换掉体形是把兼容性弄坏。
     *
     * <p>为什么用 {@link HttpServletResponse#setStatus} 而不是返回 {@code ResponseEntity}：
     * 这个方法要同时返回普通 JSON 和 {@code SseEmitter}。一旦返回类型写成
     * {@code ResponseEntity}，Spring 会改用 ResponseEntity 的处理器，它拿 body 去找
     * {@code HttpMessageConverter}，SseEmitter 会被当普通对象序列化成一段 JSON ——
     * 流式对话直接坏掉，而且只在真用流式时才现形。改状态码不该弄坏流式。
     */
    private static Map<String, Object> gatewayError(
            HttpServletResponse response, HttpStatus status,
            String code, String type, String message) {
        response.setStatus(status.value());
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("message", message);
        err.put("type", type);
        err.put("code", code);
        return Map.of("error", err);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> castMessages(Object o) {        if (o instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }
}
