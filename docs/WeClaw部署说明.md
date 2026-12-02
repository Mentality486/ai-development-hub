# WeClaw 微信接入部署说明

> 本文是**部署操作手册**。协议层的核实结论（为什么这么接）见
> [WeClaw协议核实报告](WeClaw协议核实报告.md)。

## 一、链路长什么样

```
手机微信
   │  你给「小明的微信号」发一条消息
   ▼
微信 ClawBot (iLink) 中继
   │  WeClaw 用出站长轮询拉取（不需要公网 IP、不需要端口转发）
   ▼
WeClaw（WSL 里跑，单 Go 二进制，监听 127.0.0.1:18011）
   │  HTTP 模式：POST http://127.0.0.1:18080/v1/chat/completions
   ▼
Spring Boot Hub（总指挥小明）
   │  识别意图 → 拆解 → 派 Agent → 验收 → 汇总
   ▼
回复原路返回微信
```

**关键约束**：WeClaw 只做网关，所有消息必须先到 Hub。这是需求的核心原则
（"微信消息必须优先发送给 Spring Boot Hub，不允许绕过总指挥直接调用底层 Agent"）。
WeClaw 的 ACP / CLI 模式虽然更"顺"，但它们是**直接**把消息交给 Agent，Hub 不在链路上，
所以本项目只用它的 **HTTP 模式**。

## 二、前置条件

| 项 | 要求 | 当前状态 |
|---|---|---|
| Go | **1.25+**（WeClaw 要求） | ❌ **未安装**，需先装 |
| 微信号 | 一个闲置号，能扫码登录 | 由你提供 |
| Hub | 已在 18080 运行 | ✅ |
| 网关口令 | `deploy/.env` 里的 `HUB_GATEWAY_TOKEN` | ✅ 已生成 |

装 Go（Ubuntu 24.04）：

```bash
# 用官方二进制而不是 apt（apt 的版本通常落后，达不到 1.25）
cd /tmp
VER=1.25.4
curl -fsSLO "https://go.dev/dl/go${VER}.linux-amd64.tar.gz"
sudo rm -rf /usr/local/go
sudo tar -C /usr/local -xzf "go${VER}.linux-amd64.tar.gz"
echo 'export PATH=$PATH:/usr/local/go/bin:$HOME/go/bin' >> ~/.bashrc
export PATH=$PATH:/usr/local/go/bin:$HOME/go/bin
go version    # 应输出 go1.25.4
```

## 三、编译与安装 WeClaw

需求要求"weclaw 目录只做配置/部署，不随意复制或大规模修改上游源码"，
所以这里**不把源码拷进项目**，只在项目外 clone 并编译：

```bash
mkdir -p ~/tools && cd ~/tools
git clone https://github.com/Tespera/weclaw.git
cd weclaw
go build -o ~/tools/weclaw-bin/weclaw ./...
~/tools/weclaw-bin/weclaw --version
```

> 用官方 Release 二进制也行（`https://github.com/Tespera/weclaw/releases`），
> 但自己编译能确保版本与当前 main 一致。

## 四、扫码登录

```bash
~/tools/weclaw-bin/weclaw login
```

终端会打印二维码（或用 `--qr-file` 输出成图片）。用**闲置的那个微信号**扫。

登录态存在 `~/.weclaw/`。这一步必须你本人操作 —— 扫码需要手机。

> **风险提示**：微信个人号 Bot 走的是 iLink 非官方协议，存在账号风控风险。
> 用闲置号、只跟自己聊、不群发，是降低风险的唯一办法。这条在
> `docs/系统安全设计.md` 里也记过。

## 五、配置 WeClaw 指向 Hub

编辑 `~/.weclaw/config.json`：

```json
{
  "default_agent": "hub",
  "agents": {
    "hub": {
      "type": "http",
      "endpoint": "http://127.0.0.1:18080/v1/chat/completions",
      "api_key": "从 deploy/.env 的 HUB_GATEWAY_TOKEN 取",
      "model": "xiaoming",
      "max_history": 20
    }
  }
}
```

字段含义（核实自 WeClaw 源码 `config/config.go` 与 `agent/http_agent.go`）：

| 字段 | 作用 |
|---|---|
| `type: "http"` | 用 HTTP 模式（唯一能保证"消息先到 Hub"的模式） |
| `endpoint` | Hub 的 OpenAI 兼容入口 |
| `api_key` | WeClaw 会加 `Authorization: Bearer <key>` 头，Hub 正好认这个 |
| `model` | 原样透传给 Hub，Hub 侧只当标签用（真正的模型由小明的接入点决定） |
| `max_history` | WeClaw 本地保留的历史条数。**Hub 侧自己也维护上下文**，两者不冲突 |

把 `api_key` 换成实际值：

```bash
cd /home/wangchong/projects/ai-development-hub
source deploy/.env
python3 - <<PY
import json, os, pathlib
p = pathlib.Path.home() / ".weclaw/config.json"
cfg = json.loads(p.read_text()) if p.exists() else {}
cfg["default_agent"] = "hub"
cfg.setdefault("agents", {})["hub"] = {
    "type": "http",
    "endpoint": "http://127.0.0.1:18080/v1/chat/completions",
    "api_key": os.environ["HUB_GATEWAY_TOKEN"],
    "model": "xiaoming",
    "max_history": 20,
}
p.parent.mkdir(parents=True, exist_ok=True)
p.write_text(json.dumps(cfg, ensure_ascii=False, indent=2))
print("已写入", p)
PY
```

## 六、启动

```bash
~/tools/weclaw-bin/weclaw start
```

验证链路：

1. 打开管理后台 → **微信连接**，点「检查连接」，应显示"网关可达"；
2. 在**白名单**里加一条，`externalUserId` 填你自己的微信标识
   （形如 `wxid_xxx@im.wechat`；不知道的话可以先随便填一个，
   因为 HTTP 模式本来就拿不到真实标识，系统会按"第一个允许的用户"处理）；
3. 手机微信给小明发一条消息，应该能收到回复；
4. 回到**微信连接**页，会话列表会出现一条记录，点进去能看到 IN / OUT 两条消息。

## 七、注册成系统服务（开机自启）

WSL 的 systemd 已启用（`systemctl is-system-running` = running），
可以做成用户级服务：

```bash
mkdir -p ~/.config/systemd/user
cat > ~/.config/systemd/user/weclaw.service <<'EOF'
[Unit]
Description=WeClaw WeChat bridge
After=network-online.target

[Service]
Type=simple
ExecStart=/home/wangchong/tools/weclaw-bin/weclaw start
Restart=always
RestartSec=10
Environment=PATH=/usr/local/go/bin:/home/wangchong/go/bin:/usr/local/bin:/usr/bin:/bin

[Install]
WantedBy=default.target
EOF

systemctl --user daemon-reload
systemctl --user enable --now weclaw.service
systemctl --user status weclaw.service
```

> `loginctl show-user wangchong -p Linger` 已是 `Linger=yes`，
> 所以用户级服务能在没有登录会话时也常驻。

## 八、已知限制（必须知道，否则会误判）

### 8.1 HTTP 模式不传发送者标识

这是最大的限制。核实结论：WeClaw 的 `agent/http_agent.go` 里

```go
reqBody := map[string]interface{}{
    "model":    a.model,
    "messages": messages,
}
```

**只有这两个字段**。它的 `conversationID`（微信用户标识）是本地历史键，不会发出来。

后果：Hub 无法区分"是哪个微信用户发的"。

本系统的处理：
- 按"第一个允许的白名单用户"作为默认身份；
- 会话的 `identity_source` 标为 **INFERRED**（页面上显示「推断」标签）；
- 消息照常处理、照常落库、照常回复。

**这意味着单账号自用完全没问题，多人共用会串上下文。**
页面上那个「推断」标签就是为了让这件事可见，而不是悄悄发生。

### 8.2 无法主动推送（除了 24 小时窗口内）

WeClaw 的 `/api/send` 在两种情况下返回 **503**：
- `reason: "window"` —— 微信 24 小时推送窗口已过期
- `reason: "network"` —— 网络不通

这时消息进了它的待发箱，会在你下次发消息时自动补发。
本系统把 503 识别为 `QUEUED` 而不是失败 —— 当失败处理会让你反复重试，
反而更容易触发风控。

### 8.3 群聊 @AI 未验证

需求明确"普通微信群 @AI 暂不列为第一阶段验收功能，必须经过独立技术验证后才能纳入"。
WeClaw 的 README 没有承诺群聊能力，本项目也不假设它可用。

## 九、多用户怎么办

三条路，按成本排序：

1. **维持单账号自用**（当前）—— 零成本，够用。
2. **给 WeClaw 打个小补丁**：在 `http_agent.go` 的 `reqBody` 里加一行
   `"user": conversationID`。MIT 协议，改动只有几行，不属于"大规模修改上游源码"。
   改完 Hub 侧的 `ChannelIdentityService` 会自动识别为 `IDENTIFIED`，无需改代码。
3. **多实例 + 多个微信号**：每个号一个 `api_addr`，Hub 按端口区分。不现实。

要往多用户走，推荐第 2 条。

## 十、排障

| 现象 | 原因 | 处理 |
|---|---|---|
| 「检查连接」显示不可达 | WeClaw 没启动 | `weclaw start`，或看 `systemctl --user status weclaw` |
| 微信发了消息但 Hub 没反应 | `default_agent` 不是 `hub` | 检查 `~/.weclaw/config.json` |
| Hub 返回 60002「还没有被授权」 | 白名单为空 | 在「微信连接 → 白名单」加一条 |
| 回复内容为空 | 小明的大模型不可用 | 到「跟小明说话」点「测一下通不通」 |
| 消息显示「失败」 | 发送被拒 | 看 `send_error` 字段，多是 24 小时窗口过期，等下次发消息会自动补发 |
| 页面消息回放为空 | 会话刚建还没消息 | 发一条消息再看 |

看日志：

```bash
tail -f ~/ai-hub/runtime/hub.log | grep -i channel
```
