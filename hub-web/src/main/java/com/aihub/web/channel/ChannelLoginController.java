package com.aihub.web.channel;

import com.aihub.channel.mapper.ChannelCredentialMapper;
import com.aihub.channel.wechat.WeChatLoginService;
import com.aihub.channel.wechat.WeChatPoller;
import com.aihub.common.R;
import com.aihub.system.audit.AuditService;
import com.aihub.system.audit.entity.AuditLog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 微信登录（自研 iLink 通道）。
 *
 * <p>与 {@link ChannelController} 分开是因为职责不同：那个管渠道配置与消息回放，
 * 这个只管"扫码登录"这一件事。合在一起会让单类过长，也不便于按功能权限控制。
 *
 * <p>接口设计要点：
 * <ul>
 *   <li>{@code POST /api/channel/login/start} 返回 loginId + 二维码，前端展示；</li>
 *   <li>{@code GET /api/channel/login/poll?loginId=} 前端轮询状态，
 *       长轮询在服务端，前端每 2 秒调一次即可；</li>
 *   <li>凭据（bot_token）**绝不出现在任何响应里**。</li>
 * </ul>
 *
 * <p><b>多微信号</b>：每个端点都接受可选的 {@code channelKey}。
 * 这是"一个号一条渠道"的落点 —— 不带参数时落到默认渠道，保持单号时代的用法；
 * 带了就只动那条渠道。以前这些端点全都写死默认渠道，第二个号扫码会顶掉第一个号。
 */
@RestController
@RequestMapping("/api/channel/login")
public class ChannelLoginController {

    private final WeChatLoginService loginService;
    private final WeChatPoller poller;
    private final ChannelCredentialMapper credentialMapper;
    private final AuditService audit;

    public ChannelLoginController(WeChatLoginService loginService,
                                  WeChatPoller poller,
                                  ChannelCredentialMapper credentialMapper,
                                  AuditService audit) {
        this.loginService = loginService;
        this.poller = poller;
        this.credentialMapper = credentialMapper;
        this.audit = audit;
    }

    /** 当前是否已登录（只看库里有没有可用凭据，不调微信）。 */
    @GetMapping("/status")
    public R<Map<String, Object>> status(@RequestParam(required = false) String channelKey) {
        return R.ok(loginService.currentCredential(channelKey));
    }

    /**
     * 发起登录：取二维码。
     *
     * <p>渠道标识可以放查询串，也可以放 body（{@code {"channelKey":"wechat-2"}}）。
     * 两种都收是因为前端有两条调用路径，强行统一反而要改两处。
     */
    @PostMapping("/start")
    public R<Map<String, Object>> start(
            @RequestParam(required = false) String channelKey,
            @RequestBody(required = false) Map<String, Object> body) {
        String key = channelKey;
        if (key == null && body != null && body.get("channelKey") != null) {
            key = String.valueOf(body.get("channelKey"));
        }
        return R.ok(loginService.startLogin(key));
    }

    /** 查一次扫码状态。前端每 2 秒调一次。 */
    @GetMapping("/poll")
    public R<Map<String, Object>> poll(@RequestParam String loginId) {
        return R.ok(loginService.pollLogin(loginId));
    }

    /** 退出登录。 */
    @PostMapping("/logout")
    public R<Void> logout(
            @RequestParam(required = false) String channelKey,
            @RequestBody(required = false) Map<String, Object> body) {
        String key = channelKey;
        if (key == null && body != null && body.get("channelKey") != null) {
            key = String.valueOf(body.get("channelKey"));
        }
        loginService.logout(key);
        return R.ok(null, "已退出登录");
    }

    /**
     * 手动启停轮询。
     *
     * <p>正常情况下轮询随应用启动自动跑，这个接口用于排障：
     * 想临时停掉看日志、或登录后手动拉起。
     */
    @PostMapping("/poller")
    public R<Map<String, Object>> togglePoller(@RequestParam boolean start) {
        if (start) {
            poller.start();
        } else {
            poller.stop();
        }
        boolean running = poller.isRunning();
        // 停掉轮询 = 微信不再收消息，而且页面上没有任何报错、只是"发什么都没反应"。
        // 这类静默影响用户感知的动作必须留痕，否则排查时只能靠猜。
        audit.ok(AuditLog.ACTION_EXECUTE, AuditLog.TARGET_CHANNEL, "wechat-poller",
                (start ? "启动了" : "停掉了") + "微信消息轮询",
                start ? "轮询已启动，后台会重新开始拉取消息"
                      : "轮询已停止，微信不再接收消息。排查完记得重新启动");
        return R.ok(Map.of("running", running));
    }

    /**
     * 轮询器运行状态 + 每个号的凭据概况（不含 token）。
     *
     * <p>返回全部启用凭据而不只是第一条：多号之后页面上要能一眼看出
     * "三个号都在轮询、各自的最后一次拉取时间"，只给第一条等于让用户盲猜。
     */
    @GetMapping("/poller")
    public R<Map<String, Object>> pollerStatus() {
        var list = credentialMapper.selectEnabled();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", poller.isRunning());
        m.put("workerCount", poller.workerCount());
        m.put("credentialCount", list.size());
        List<Object> creds = new ArrayList<>();
        for (var c : list) {
            creds.add(c.safeSummary());
        }
        m.put("credentials", creds);
        if (!list.isEmpty()) {
            // 保留旧字段：老前端只读 credential，删掉会让它显示空白
            m.put("credential", list.get(0).safeSummary());
        }
        return R.ok(m);
    }

    /** 清掉失效凭据，便于重新登录。 */
    @DeleteMapping("/credential")
    public R<Void> dropCredential(@RequestParam(required = false) String channelKey) {
        loginService.logout(channelKey);
        return R.ok(null, "已清除登录状态，请重新扫码");
    }

    // 注：扫码登录成功与退出登录的审计记在 WeChatLoginService 里，
    // 因为真正"绑定/解绑"发生在那两层：pollLogin 里 persist() 落库那一刻，
    // 以及 logout() 标记凭据失效那一刻。放在 Controller 会漏掉
    // 「前端轮询导致状态推进」这条路径（那时并没有新的 HTTP 写请求）。
}
