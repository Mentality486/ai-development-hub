# WeClaw 协议核实报告

> 本文是**读源码**得出的结论，不是猜的。核实对象：[Tespera/weclaw](https://github.com/Tespera/weclaw) main 分支，
> 关键文件 `agent/http_agent.go`、`agent/acp_agent.go`、`agent/cli_agent.go`、`config/config.go`、`cmd/start.go`。
>
> 结论直接影响架构选型，所以每条都标注了**证据位置**。

## 一、结论速览

| 问题 | 结论 | 证据 |
|---|---|---|
| HTTP 模式入站是否带发送者 ID？ | **不带。只有 `model` + `messages`** | `agent/http_agent.go:92-96` |
| HTTP 模式能否加自定义 header？ | **能**，`headers` 配置项 | `config/config.go:42` |
| `conversationID` 会发给服务端吗？ | **不会**，它只是 WeClaw 本地的历史键 | `agent/http_agent.go:29`、`buildMessages()` |
| ACP 模式能拿到发送者 ID 吗？ | **能，但是间接的** —— 拼进 system prompt | `cmd/start.go:497-513` |
| ACP 模式的 `session/new` 带 cwd 吗？ | **带**，`cwd` 配置项 | `agent/acp_agent.go:216` |
| 能否绕过 WeClaw 直连微信？ | **不能**，iLink 协议未公开 | 见第五节 |

## 二、HTTP 模式的真实请求体

`agent/http_agent.go` 的 `Chat()`：

```go
reqBody := map[string]interface{}{
    "model":    a.model,
    "messages": messages,
}
```

就这两个字段。**没有发送者 ID、没有消息 ID、没有会话 ID。**

`buildMessages()` 拼出来的 `messages` 只有三种 role：

```go
if a.systemPrompt != "" {
    messages = append(messages, ChatMessage{Role: "system", Content: a.systemPrompt})
}
if hist, ok := a.history[conversationID]; ok {
    messages = append(messages, hist...)   // 历史在 WeClaw 本地
}
messages = append(messages, ChatMessage{Role: "user", Content: message})
```

**这意味着 R1 风险确认成立**：HTTP 模式下 Hub 收到的请求里，无法区分是哪个微信用户发的。

### 2.1 但有一个可用的钩子：自定义 header

`config/config.go` 的 `AgentConfig` 有：

```go
Headers map[string]string `json:"headers,omitempty"`  // extra HTTP headers (http type)
```

而 `http_agent.go` 会逐个设上去：

```go
for k, v := range a.headers {
    req.Header.Set(k, v)
}
```

**所以可以配一个固定 header 当共享密钥**（用于 Hub 侧鉴权），但它同样是**所有用户共用的**，
不能用来区分用户。这一点很关键 —— 它能解决"鉴权"，解决不了"会话隔离"。

## 三、ACP 模式：发送者 ID 是"间接"拿到的

`cmd/start.go` 里给 ACP agent 注入了 `SessionContext`：

```go
func wechatSessionContext(conversationID string) string {
    return fmt.Sprintf(`你正在通过微信（weclaw 桥接）与用户对话，用户在手机上阅读你的回复。
当前微信用户 ID：%[1]s
需要把本机文件（图片、文档、压缩包等任意类型）发给用户时，直接执行：
  %[2]s send --to %[1]q --media <本地路径>
...
`, conversationID, exe, messaging.InboxDir())
}
```

而 `acp_agent.go` 的 `sessionMeta()` 把它拼进 `session/new` 的 `_meta.systemPrompt.append`：

```go
return map[string]interface{}{
    "systemPrompt": map[string]interface{}{"append": strings.Join(parts, "\n\n")},
}
```

**结论**：ACP 模式下发送者 ID **只出现在给 Agent 的 system prompt 文本里**，
不是结构化字段。Hub 若要通过 ACP 拿用户身份，得从 system prompt 里正则提取 —— 能work，但很脏，
而且依赖 WeClaw 的措辞不变。

**这也是为什么 ACP 模式不可行作为 Hub 的主通道**：Hub 要做的是"接一条消息、判意图、调度 Agent"，
它需要的是**结构化的用户标识**，而不是一段自然语言文本。让总指挥去解析 system prompt 里的
"当前微信用户 ID：xxx" 属于典型的技术债。

## 四、三条通路的实际能力对比

| 维度 | HTTP 模式 | ACP 模式 | CLI 模式 |
|---|---|---|---|
| 发送者 ID | ❌ 完全没有 | ⚠️ 只在 system prompt 文本里 | ⚠️ 同上（进程级，无结构） |
| 会话历史 | WeClaw 本地维护 | Agent 侧 session | Agent 侧 session |
| Hub 能控制流程 | ✅ 完全 | ❌ 被 WeClaw 直连 Agent | ❌ 同上 |
| 需要装什么 | 无（Hub 自带接口） | 需 ACP 适配器 | 需 CLI |
| 符合需求"消息必须先到 Hub" | ✅ | ❌ **绕过 Hub** | ❌ **绕过 Hub** |

**这是决定性的**：需求原文明确要求"微信消息必须优先发送给 Spring Boot Hub，不允许绕过总指挥直接调用底层 Agent"。
ACP 与 CLI 模式都是 WeClaw **直接**把消息交给 Agent，Hub 根本不在链路上 —— 功能上更"顺"，
但违背了项目的核心原则。

所以**必须用 HTTP 模式**，即使它有 R1 这个缺陷。

## 五、为什么不能绕过 WeClaw 自己做微信接入

WeClaw 建立在微信 **ClawBot (iLink) 协议**上，这是未公开的私有协议。它靠长轮询
（`WeClaw long-polls WeChat over outbound HTTPS`）工作，不是标准的 webhook 回调。

自己实现意味着逆向私有协议 —— 需求第二十条规定"遇到无法确认的第三方协议或功能，
不允许编造实现，必须先验证"。这里既无法验证（无公开文档），也不该逆向（违反服务条款风险）。

## 六、R1 风险的应对方案

既然必须走 HTTP 且拿不到发送者 ID，可选的路只有三条：

### 方案 A：单账号单会话（最小可用）
所有微信消息进同一个会话。**代价**：多人同时用会串上下文，违背需求"不能把所有微信用户的对话放在同一个上下文中"。
**只适合单人自用**。

### 方案 B：多实例 + 每实例一个微信号
每个微信用户配一个 WeClaw 实例（不同 `api_addr`），Hub 按**端口**区分用户。
**代价**：需要多个微信号，不现实。

### 方案 C：消息内容里带标识（务实方案）
在 WeClaw 侧让用户消息携带可识别前缀，Hub 解析。
**代价**：要求用户每次输入前缀，体验差。

### 方案 D：改造 WeClaw（最彻底但最重）
WeClaw 是 MIT 开源。给 `http_agent.go` 的 `reqBody` 加一个字段（如 `"user": conversationID`），
改动只有几行。**这是唯一能既走 HTTP 又拿到结构化发送者 ID 的办法。**

需求对此有明确态度："weclaw 目录只做配置/部署，不随意复制或大规模修改上游源码"。
但**几行的补丁**不属于"大规模修改"，且这是唯一能满足"消息先到 Hub + 会话隔离"两条硬要求的路径。

## 七、建议

**先按方案 A 交付一个能跑通的微信链路**（单账号、单会话、白名单单人），
把 `/v1/chat/completions` → Hub → 总指挥 → Agent → 回复的完整闭环验证掉。
这是需求第六阶段的验收标准（"微信消息能够进入 Hub"、"Agent 完成后微信能收到结果"），
方案 A 完全能满足。

**同时把 R1 与方案 D 写进文档**，等真的要多人用时再决定是否打补丁。
理由：现在没有第二个微信号可用，多用户场景还不存在，为它提前改上游源码是过早优化。

## 八、附：核实过程中确认的配置形态

`~/.weclaw/config.json`：

```json
{
  "default_agent": "hub",
  "agents": {
    "hub": {
      "type": "http",
      "endpoint": "http://127.0.0.1:18080/v1/chat/completions",
      "api_key": "<HUB_GATEWAY_TOKEN>",
      "model": "xiaoming",
      "headers": { "X-Hub-Token": "<HUB_GATEWAY_TOKEN>" },
      "max_history": 20
    }
  }
}
```

`api_addr` 默认 `127.0.0.1:18011`，用于 Hub 主动推消息（`POST /api/send`，
体 `{"to":"<user_id>@im.wechat","text":"..."}`，本地路径媒体只接受 loopback 调用者）。

`api_key` 非空时会加 `Authorization: Bearer <key>` 头 —— Hub 的 `/v1/chat/completions`
本来就支持 Bearer 与 `X-Hub-Token` 两种，正好对上。
