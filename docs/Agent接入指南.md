# 接入一个新的 Agent

这份文档对应阶段八 8.8「Agent 扩展机制」。

**先说结论**：如果你的新 Agent 行为属于已有三族之一，只改 YAML，不写 Java。
真正需要改代码的只有一种情况 —— 它的中转写法和认证查询方式都是新的。

---

## 一、先搞清楚：什么决定了 Agent 能不能接进来

系统里有两层，别混：

| 层 | 管什么 | 存在哪 |
| --- | --- | --- |
| **注册表**（`agent_registry`） | 这台机器上有哪个 Agent、路径、版本、状态、并发上限、当前模型 | MySQL，可由前端「Agent 管理」改 |
| **适配规格**（`hub.agent-adapters`） | 这个 Agent **怎么走中转**、**怎么查认证** | `application-dev.yml` |

注册表回答"它在哪"，适配规格回答"它怎么用"。

早期这两件事混在一起：`AgentModelRelay` 和 `AgentProbe` 里各有 `switch (agentKey)`，写死了三个名字。
"支持新 Agent"于是必须改代码重新打包，和需求里"必须支持后续扩展新的 Agent"直接冲突。现在拆开了。

---

## 二、最常见的情况：行为属于已有三族

### 2.1 先确认它是不是 ACP

系统与 Agent 的唯一执行通道是 **ACP（JSON-RPC over stdio）**。判断方法：

```bash
# 直接试，能看到 JSON-RPC 握手就说明支持
<你的命令> --help        # 找 acp / agent 相关子命令
echo '' | timeout 5 <acp命令>
```

三个已知工具的 ACP 入口长这样，作为参照：

| Agent | ACP 启动命令 |
| --- | --- |
| Claude Code | `claude-agent-acp`（独立适配器包） |
| Codex | `codex-acp`（独立适配器包） |
| OpenCode | `opencode acp`（内置子命令） |

**没有 ACP 入口的，现在接不进来**。不要写一个假适配器假装支持 —— 那会让调度器把任务派过去然后永远等不到结果。

### 2.2 判断它的中转属于哪一族

看它怎么接受"换个 API 端点"这件事：

| flavor | 特征 | 验证方式 |
| --- | --- | --- |
| `CLAUDE` | 纯环境变量：`ANTHROPIC_BASE_URL` / `ANTHROPIC_MODEL` / `CLAUDE_CONFIG_DIR` | `ANTHROPIC_BASE_URL=http://... claude -p "hi"` 能通 |
| `CODEX` | 必须写 `<配置目录>/config.toml` 声明 `model_provider` | 参考 `AgentModelRelay.codexEnv()` |
| `OPENCODE` | 写一份 JSON，模型名要 `provider/模型` 形式 | 参考 `AgentModelRelay.opencodeEnv()` |
| `NONE` | 不认中转，或你不想让它走中转 | 用官方账号照样能跑 |

`NONE` 不是"不支持"，是"按原生认证跑"。很多 Agent 用自己的账号登录就完全可用，
把 `flavor` 填 `NONE` 是最稳妥的起点 —— 先让它能跑，再考虑要不要接中转。

### 2.3 加配置

```yaml
hub:
  agent-adapters:
    adapters:
      # 新增一项，key 就是 agentKey
      newagent:
        flavor: NONE                       # 先跑通再说
        auth-command: ""                   # 没有官方状态查询就留空
        auth-probe: NONE
        acp-command: /usr/local/bin/newagent-acp   # 留空则用注册表里的
```

重启后端即生效。

### 2.4 在注册表里登记

两种方式：

**方式一：前端**「Agent 管理」→ 新增 → 填 `agentKey`、显示名、可执行文件绝对路径、ACP 命令。

**方式二：SQL**

```sql
INSERT INTO agent_registry
  (agent_key, display_name, agent_type, executable_path, protocol, acp_command, max_concurrency, work_dir)
VALUES
  ('newagent', 'New Agent', 'ACP',
   '/usr/local/bin/newagent', 'ACP', '/usr/local/bin/newagent-acp', 1,
   '/home/<你>/ai-hub/worktrees')
ON DUPLICATE KEY UPDATE acp_command = VALUES(acp_command);
```

`executable_path` 必须是 **WSL 绝对路径**，不能依赖 PATH。
实测不设 PATH 时 `claude` 会命中 `/mnt/d/ProgramFiles/nvm/nodejs/claude` 这个 Windows shim，
报 `Exec format error` —— 文件在、能取版本、一跑就死。

### 2.5 验证

```bash
curl -X POST http://127.0.0.1:18080/api/agents/discover \
  -H "Authorization: Bearer $TOKEN"
```

探测是三级递进，任一级失败就停在对应状态：

| 状态 | 含义 |
| --- | --- |
| `NOT_INSTALLED` | L1 文件不存在或不可执行 |
| `ERROR` | L2 文件在但跑不起来（典型：Exec format error） |
| `INSTALLED` | L3 没有可用的 ACP 命令 |
| `UNAUTHENTICATED` | ACP 握手成功但认证不可用 |
| `CONNECTABLE` / `ONLINE` | 握手成功且真发了一条 prompt 收到回复 |

**判据是"真发一条 prompt"**，不是"会话建起来了"。实测踩过：Claude 建会话成功，
一发 prompt 返回 `{"code":-32000,"message":"Authentication required"}`。

### 2.6 配能力权重

新 Agent 默认没有能力记录，`DispatchScorer` 给它的匹配分是 0，任务永远派不到它。

在「Agent 管理 → 能力配置」里勾上它能干的活并给权重，或者：

```sql
INSERT INTO agent_capability (agent_id, capability_code, capability_name, weight, supported)
SELECT id, 'CODE_READ', '代码阅读', 60, 1 FROM agent_registry WHERE agent_key = 'newagent'
ON DUPLICATE KEY UPDATE weight = VALUES(weight);
```

能力码见 `TaskPlanner` 与 `DispatchScorer`：`JAVA_DEV` / `SPRING_BOOT` / `REFACTOR` /
`CODE_READ` / `BUGFIX` / `ARCH_ANALYSIS` / `CODE_REVIEW` / `TESTING` / `MULTI_MODEL` / `AUX_DEV`。

---

## 三、附件：完整的最小可用例子

假设要接一个假想的 `qwen-code`，它有 ACP 入口、认 OpenAI 兼容端点但通过环境变量配置。

```yaml
hub:
  agent-adapters:
    adapters:
      qwen-code:
        flavor: NONE
        auth-command: ""
        auth-probe: NONE
        acp-command: /home/wangchong/.npm-global/bin/qwen-code-acp
```

```sql
INSERT INTO agent_registry
  (agent_key, display_name, agent_type, executable_path, protocol, acp_command, max_concurrency, work_dir)
VALUES ('qwen-code', 'Qwen Code', 'ACP',
        '/home/wangchong/.npm-global/bin/qwen-code', 'ACP',
        '/home/wangchong/.npm-global/bin/qwen-code-acp', 1,
        '/home/wangchong/ai-hub/worktrees')
ON DUPLICATE KEY UPDATE display_name = VALUES(display_name);

INSERT INTO agent_capability (agent_id, capability_code, capability_name, weight, supported)
SELECT id, c.code, c.name, 55, 1
FROM agent_registry, (
  SELECT 'CODE_READ' AS code, '代码阅读' AS name UNION ALL
  SELECT 'BUGFIX', 'Bug 修复'
) c
WHERE agent_key = 'qwen-code'
ON DUPLICATE KEY UPDATE weight = VALUES(weight);
```

重启后端 → `POST /api/agents/discover` → 看状态是不是 `ONLINE`。

---

## 四、需要改代码的情况

只有当**中转写法**或**认证解析**是全新的时候才需要动代码。

### 4.1 中转写法是新的

1. `RelayFlavor` 加一个枚举值
2. `AgentModelRelay` 加一个 `xxxEnv(Path dir, String model)` 方法
3. `prepare(...)` 的 switch 加一个分支
4. `AgentAdapterProperties.defaults()` 不需要动（新 Agent 在 YAML 里配）

**不要**把配置写成"猜"：新工具的配置格式必须实测。曾经的教训是 Codex 的
`wire_api = "chat"` —— 文档里有、代码里认、0.172 版本一写就启动失败。

### 4.2 认证解析是新的

1. `AuthProbe` 加一个枚举值
2. 实现 `parse(String)` 的对应分支
3. 在 `AuthProbeTest` 里补用例，**包括"判不准时返回 UNKNOWN 而不是猜"**

判不准时的默认值必须是 `UNKNOWN`，不是 `UNAUTHENTICATED`：猜错方向的代价不对称 ——
标成"未认证"会让人去重装重登（其实能跑），标成"不确定"只是多点一次健康检查。

---

## 五、别做的事

| 别做 | 为什么 |
| --- | --- |
| 用假适配器包一层 CLI 当 ACP | 调度器会把任务派过去然后永远等不到结果 |
| 把 `executable_path` 写成 `claude` 这种裸命令 | 会命中 PATH 里的 Windows shim，报 Exec format error |
| 跳过能力权重配置 | 匹配分 0，任务永远不派给它，而状态显示"在线"，最难查 |
| 在 `auth-command` 里写读凭据文件的命令 | 会打印 token 进日志，且违反"只用官方安全入口"的约束 |
| 假设新 Agent 能共享别的工具的配置文件 | 三个已知工具都不能，各写各的 |
