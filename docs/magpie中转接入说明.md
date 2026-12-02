# magpie 中转接入说明

> 结论先行：**magpie 让 Claude Code 用上了 workbuddy 的 DeepSeek-V4.1-Flash**，而且三个 Agent
> （Claude Code / Codex / OpenCode）都能共用同一个网关。三条 CLI 通路 + 三条 ACP 通路共 **6 条全部
> 实测走通**，本系统已切换到这条链路。

## 一、为什么需要它

三个编码 Agent 默认都要各自的官方认证：Claude Code 要 Anthropic 账号、Codex 要 ChatGPT 订阅。
但它们都支持改接口地址，把请求发给任何兼容的 API。

以前的做法是直连 DeepSeek 官方接口（`api.deepseek.com`）。问题是：那只能用 DeepSeek 自己卖的
API 额度，用不了订阅制里已经付过钱的额度。

**magpie 补上的正是这一环**：它在你本机跑一个网关，把「订阅/账号额度」转成标准的
OpenAI / Anthropic / Gemini 接口。于是 Claude Code 可以跑在 workbuddy 的 DeepSeek 上。

> **修正一条旧结论**：早期本文档的前身写过「WorkBuddy 不能当中转」，依据是它自己的客户端没有暴露
> OpenAI 兼容接口（`/v1/models` 返回空、四个常见端口全 404）。这个判断只对了一半 —— **workbuddy 的
> 桌面客户端确实没有，但 magpie 网关替它做了转换**。现在这条结论已作废。

## 二、本机现状（实测）

| 项目 | 实测结果 |
|---|---|
| magpie 是否装在 WSL | **没有**（`~/.magpie`、`~/.config/magpie` 都不存在） |
| 网关是否可访问 | **可以**，`http://127.0.0.1:3425` |
| 它跑在哪 | **Windows 侧**。WSL 内 `ss -ltnp \| grep 3425` 无监听，靠 WSL2 的 localhost 转发直达 |
| 是否需要密钥 | **不需要**。不带 `Authorization` 头也是 200 |
| 是否需要端口映射 | **不需要**。WSL2 localhost forwarding 已经打通 |

这一点很重要：网关在 Windows、Agent 在 WSL，听起来要额外配置，实际什么都不用做。

## 三、可用模型（`GET /v1/models`）

```
group/never-stuck              workbuddy    永不卡住（路由组，额度耗尽自动换账号）
deepseek/deepseek-flash        deepseek     DeepSeek-V4.1-Flash
workbuddy/hy4flash-free        workbuddy    Hy4 flash
workbuddy/deepseek-v4.1-flash  workbuddy    DeepSeek-V4.1-Flash   ← 当前使用
```

**关键差别：模型 ID 是 `provider/model` 形式，与直连 DeepSeek 的裸名完全不同。**

- 直连 DeepSeek：`deepseek-flash`、`deepseek-v4-pro`
- 经 magpie：`workbuddy/deepseek-v4.1-flash`、`group/never-stuck`

两者不可混用。把裸名发给 magpie 会报模型不存在；把带前缀的名字发给 DeepSeek 官方同样会被拒。

## 四、实测通过的 6 条通路

### 4.1 接口能力

| 能力 | 端点 | 结果 |
|---|---|---|
| OpenAI 兼容 | `POST /v1/chat/completions` | ✅ 返回 `PONG`，usage 17/2/19 |
| Anthropic 兼容 | `POST /v1/messages`（需 `anthropic-version: 2023-06-01`） | ✅ 返回 `{"content":[{"text":"PONG","type":"text"}],"stop_reason":"end_turn"}` |
| 流式 | `"stream": true` | ✅ 标准 `data: {...}` chunk，含 `delta.content` |
| 工具调用 | `tools:[{name,input_schema}]` | ✅ 返回 `{"type":"tool_use","name":"get_weather","input":{"city":"Beijing"}}`，`stop_reason=tool_use` |
| 鉴权 | 不带 header | ✅ 仍返回 200 |

**Anthropic 兼容是 Claude Code 能用的关键**；工具调用能用，才谈得上"能干活的 Agent"。

### 4.2 三个 CLI（`-p` / `exec` / `run` 单次执行）

| Agent | 接法 | 结果 |
|---|---|---|
| Claude Code | `ANTHROPIC_BASE_URL=http://127.0.0.1:3425` + `ANTHROPIC_API_KEY=magpie-local` + `ANTHROPIC_MODEL=workbuddy/deepseek-v4.1-flash` + `ANTHROPIC_SMALL_FAST_MODEL` + `CLAUDE_CONFIG_DIR` | ✅ `PONG` |
| Codex | `CODEX_HOME/config.toml` 写 `model` + `model_provider="magpie"` + `[model_providers.magpie]`（`base_url` 用 `/v1`，`env_key=MAGPIE_API_KEY`） | ✅ `PONG`，tokens 8,956 |
| OpenCode | `OPENCODE_CONFIG` 的 JSON 里 provider 键 `magpie` + `baseURL` + `apiKey="{env:MAGPIE_API_KEY}"` + 根 `model: "magpie/workbuddy/deepseek-v4.1-flash"` | ✅ `PONG` |

### 4.3 三个 ACP 通道（本系统实际使用的路径）

| 适配器 | 版本 | 结果 |
|---|---|---|
| `claude-agent-acp` | 0.113.0 | ✅ MODEL 显示 `workbuddy/deepseek-v4.1-flash`，tokens 11794，带 `cost 0.044792 USD` |
| `codex-acp` | 0.16.0 | ✅ MODEL 显示 `workbuddy/deepseek-v4.1-flash`，used 10626/258400 |
| `opencode acp` | 1.19.6 | ✅ MODEL 显示 `magpie/workbuddy/deepseek-v4.1-flash`，tokens 7359 |

## 五、本系统怎么接的

全部通过环境变量驱动，**换供应商不改代码**（`deploy/.env`，不进 Git）：

```bash
RELAY_ENABLED=true
RELAY_PROVIDER_KEY=magpie              # 写进 Codex 的 model_provider 与 OpenCode 的 provider 键
RELAY_API_KEY_ENV=RELAY_API_KEY        # 注入子进程的变量名
RELAY_API_KEY=magpie-local             # 网关不校验，但 Claude Code 要求非空
RELAY_ANTHROPIC_BASE_URL=http://127.0.0.1:3425
RELAY_OPENAI_BASE_URL=http://127.0.0.1:3425/v1
RELAY_MODEL=workbuddy/deepseek-v4.1-flash
RELAY_MODELS=workbuddy/deepseek-v4.1-flash,workbuddy/hy4flash-free,deepseek/deepseek-flash,group/never-stuck
```

对应 `hub.model-relay.*`，由 `AgentModelRelay` 按 Agent 分别落地成环境变量或配置文件。
想切回直连 DeepSeek，只改四行：

```bash
RELAY_PROVIDER_KEY=deepseek
RELAY_API_KEY_ENV=DEEPSEEK_API_KEY
RELAY_API_KEY=sk-xxxx
RELAY_MODEL=deepseek-flash
```

### 5.1 换供应商会自动收敛（不这么做会卡死人）

换供应商时有个必然踩的坑：库里 Agent 的 `model_override` 还指着上一家的模型 ID。

实测故障：切到 magpie 后 Codex 立刻变 **ERROR** —— 它的 override 还是 `deepseek-v4-pro`，
而 magpie 上没有这个名字。更糟的是当时下拉框里也只有 deepseek 两个模型，**用户就算想改也没得选**。

`ModelOptionSync`（`@Order(0)`，排在 Agent 发现之前）负责自愈：

1. 模型清单以配置为准，启动即落库；
2. 不属于当前供应商的模型一律置为不可选（切回去、重启即恢复）；
3. 任何 Agent 的 override 若不在可用清单里，自动回落「跟随全局默认」，并写一条状态历史说明原因。

所以换供应商只需要改 `.env` + 重启，不用手工改数据库。

## 六、踩过的坑

| 坑 | 现象 | 处理 |
|---|---|---|
| 模型 ID 混用 | 直连的裸名发给 magpie → 模型不存在 | 两套 ID 不通用，配置里写清楚当前用哪套 |
| `wire_api` 不能写 | Codex 0.172 起 `wire_api = "chat"` 直接启动失败 | **不写这一项**，让它自协商 |
| 配置目录不能在 /tmp | `Refusing to create helper binaries under temporary dir "/tmp"` | 放 `~/ai-hub/runtime/agent-profiles/{agent}/` |
| Codex 告警混进正文 | output 变成 `"Model metadata for ... not found. ...PONG"` | 见下节 |
| Codex 要 git 仓库 | `Not inside a trusted directory` | 传 `--skip-git-repo-check` 或在仓库内 |

### 6.1 Codex 把 stderr 告警当消息推过来（修了两次）

第一版修法是「整行匹配告警则丢弃」。结果发现 **Codex 的告警与正文粘在同一行、没有换行**
（`"...cause issues.PONG"`），整行被判噪音 → **PONG 一起被丢了**，任务显示 `SUCCESS` 却没有输出。
这比原缺陷更糟。

第二版改成「按结束锚点精确切到告警末尾」，锚点之后的内容一律当正文保留。被剥掉的内容不是
丢弃，而是以 `NOTICE` 类型单独留痕 —— 正文干净给微信直接看，排障信息一条不少。

实测验证：三个 Agent 的 output 现在都是干净的 `PONG`，Codex 的告警出现在 `NOTICE` 行里，
且每次执行只留一条（不重复）。

## 七、安全边界

1. 网关只监听本机回环地址，不出局域网。
2. `RELAY_API_KEY` 对 magpie 无实际意义（它不校验），但值仍放 `.env` 不进 Git。
3. magpie 不能绕过本系统的审批链：Agent 的危险操作仍要过 `PermissionPolicy`。
4. `cwd` 不是安全边界（实测 Agent 能写到目录外），越界靠 `WorkspaceGuard` 事后检测 +
   `PermissionPolicy` 事前拦截，与中转无关。
5. 换网关不影响审计：每次执行仍完整落 `agent_run` / `agent_run_log`。
6. magpie 自带「密文脱敏」可选功能，但**不能依赖它**代替本系统的凭据管理 —— 密钥始终走环境变量。

## 八、magpie 自身怎么装（备查）

WSL 里目前没装，因为它跑在 Windows 侧已经够用。要装在 WSL 时：

```bash
curl -fsSL https://usemagpie.ai/install.sh | sh          # 可加 --gui / --tui
# 或
go install github.com/yetone/magpie@latest
# 或 Docker
docker run -p 3425:3425 ghcr.io/yetone/magpie:0
```

常用 CLI：

```bash
magpie provider add deepseek sk-xxxx
magpie claude deepseek/deepseek-v4-pro    # 改写 Claude Code 的配置
magpie codex moonshot/kimi-k2.5
magpie quota                              # 看各账号额度
magpie tui
```
