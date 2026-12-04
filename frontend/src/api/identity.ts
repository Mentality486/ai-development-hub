import http from './index'

/** 人格文件。path 是 WSL 绝对路径，exists 表示文件真实存在且非空。 */
export interface IdentityFile {
  path: string
  exists: boolean
  content: string
}

export interface IdentityView {
  initialized: boolean
  id?: number
  employeeNo?: string
  name?: string
  position?: string
  avatar?: string | null
  intro?: string
  channelIdentity?: string | null
  llmProvider?: string
  llmModel?: string
  status?: string
  /**
   * 这个身份是否归属于当前登录账号。
   *
   * 后端 `forUser()` 在账号还没有自己的 AI 总管时会懒建一个，
   * 而库里始终保留一条 user_id 为空的兜底身份（升级前的小明）。
   * 兜底身份返回 owned=false —— 前端据此把人格文件锁成只读。
   *
   * 只在前端拦是不够的（后端 writeFileFor 也会拒），但前端不拦的后果
   * 是用户改了半天点保存才看到失败，白费力气。
   */
  owned?: boolean
  files?: Record<string, IdentityFile>
  systemPrompt?: string
}

export interface ModelItem {
  provider: string
  modelId: string
  displayName: string
  note: string | null
}

export interface ModelList {
  items: ModelItem[]
  current: string | null
  provider: string | null
}

export interface SelfTestResult {
  provider: string
  model: string
  ok: boolean
  reply?: string
  usedModel?: string
  durationMs?: number
  error?: string
}

export type IntentName = 'CHAT' | 'QUERY' | 'CREATE_TASK' | 'REMEMBER' | 'UNKNOWN'

export interface IntentResult {
  intent: IntentName
  reason: string
  text: string
}

/**
 * 一个供应商接入点。
 *
 * keyPresent 只说明"环境里有没有这个密钥"，密钥本身永远不会传给浏览器。
 * 这一条是硬约束：密钥一进前端就会进浏览器缓存、进截图、进录屏。
 */
export interface ProviderItem {
  provider: string
  displayName: string
  baseUrl: string
  apiKeyEnv: string
  modelPrefix: string | null
  current: boolean
  keyPresent: boolean
  modelCount: number
}

export interface ProviderList {
  items: ProviderItem[]
  current: string | null
}

export const getIdentity = () => http.get<IdentityView>('/identity')
export const listIdentityModels = () => http.get<ModelList>('/identity/models')
export const switchIdentityModel = (model: string) =>
  http.post<{ llmProvider: string; llmModel: string }>('/identity/model', { model })
export const selfTest = () => http.post<SelfTestResult>('/identity/self-test', {})

/**
 * 给自己的 AI 总管改名。
 *
 * 名字会进 system prompt 的第一句，也出现在微信回话、审批单、任务日志里，
 * 所以后端不是只改一个字段 —— 它会把人格文件里的自称一起换掉。
 * 这里只传名字，用户 id 从登录态取，前端没有权限替别人改名。
 */
export const renameIdentity = (name: string) =>
  http.post<{ name: string; intro: string }>('/identity/name', { name })

export const saveIdentityFile = (path: string, content: string) =>
  http.put<void>('/identity/file', { path, content })
export const detectIntent = (text: string) =>
  http.post<IntentResult>('/chat/intent', { text })

// ---- 用量 ----

/** 用量汇总。percent 类字段可能是 null：不知道就别画。 */
export interface UsageTotals {
  calls: number
  promptTokens: number
  completionTokens: number
  totalTokens: number
  cachedTokens: number
  failures: number
  sessions: number
  cacheHitRate: number | null
  cacheHitText: string
}

export interface UsageRow {
  model?: string
  provider?: string
  scene?: string
  userId?: number | null
  userName?: string
  calls: number
  promptTokens?: number
  completionTokens?: number
  totalTokens: number
  cachedTokens?: number
  maxTotalTokens?: number
  avgDurationMs?: number
  failures?: number
}

export interface UsageDay {
  day: string
  calls: number
  promptTokens: number
  completionTokens: number
  totalTokens: number
}

export interface UsageOverview {
  days: number
  since: string | null
  totals: UsageTotals
  byModel: UsageRow[]
  byScene: UsageRow[]
  byUser: UsageRow[]
  byDay: UsageDay[]
}

/** 某段对话当前的上下文占用。known=false 表示这段对话还没被记录过。 */
export interface SessionContext {
  sessionKey: string
  scopedKey?: string
  known: boolean
  promptTokens?: number
  contextWindow?: number | null
  model?: string
  at?: string
  /** 占用百分比；分母未知时为 null，前端不要画进度条。 */
  ratio?: number | null
  error?: string
}

export const getUsage = (days = 7) => http.get<UsageOverview>(`/usage?days=${days}`)
export const getUsageRecent = (limit = 30) =>
  http.get<Array<Record<string, unknown>>>(`/usage/recent?limit=${limit}`)
export const getSessionContext = (sessionKey: string) =>
  http.get<SessionContext>(`/usage/session?sessionKey=${encodeURIComponent(sessionKey)}`)

// ---- 供应商 ----
export const listProviders = () => http.get<ProviderList>('/identity/providers')
export const switchProvider = (provider: string) =>
  http.post<{ llmProvider: string; llmModel: string }>('/identity/provider', { provider })
export const saveProvider = (body: {
  provider: string
  displayName: string
  baseUrl: string
  apiKeyEnv: string
  modelPrefix?: string | null
}) => http.post<void>('/identity/providers', body)
export const deleteProvider = (provider: string) =>
  http.delete<void>(`/identity/providers/${provider}`)
export const addModel = (body: {
  provider: string
  modelId: string
  displayName?: string
  note?: string
}) => http.post<void>('/identity/models', body)
export const deleteModel = (provider: string, modelId: string) =>
  http.delete<void>(`/identity/models?provider=${encodeURIComponent(provider)}&modelId=${encodeURIComponent(modelId)}`)

/** 意图的中文说明与配色。 */
export function intentLabel(i: IntentName): { text: string; type: 'success' | 'warning' | 'info' | 'danger' } {
  switch (i) {
    case 'CREATE_TASK':
      return { text: '要干活', type: 'warning' }
    case 'REMEMBER':
      return { text: '让我记住', type: 'success' }
    case 'QUERY':
      return { text: '查状态', type: 'info' }
    case 'CHAT':
      return { text: '聊天', type: 'success' }
    default:
      return { text: '不确定', type: 'danger' }
  }
}

/**
 * 重新开始：让后端把当前这段对话关掉（历史保留，下一句自动开新的）。
 *
 * 必须真的打到后端。以前前端只清了界面数组，后端历史还在，
 * 用户以为重置了、接着追问，小明却照样答得出来。
 */
export function resetChat(sessionKey: string) {
  return http.post<{ sessionKey: string; closed: number }>('/chat/reset', { sessionKey })
}

/** 一条落库的对话消息。role 只有 user / assistant 两种。 */
export interface ChatHistoryItem {
  id: number
  role: 'user' | 'assistant'
  text: string
  imageCount: number
  createdAt: string
}

/**
 * 读回当前这段对话已经说过的话。
 *
 * 上下文一直在后端存着（模型也一直在接着上文回），缺的只是界面回读 ——
 * 不问后端的话，刷新一次就只剩空白，看上去像"没保存上下文"。
 */
export function getChatHistory(sessionKey: string, limit = 60) {
  return http.get<{ sessionKey: string; items: ChatHistoryItem[]; count: number }>(
    `/chat/history?sessionKey=${encodeURIComponent(sessionKey)}&limit=${limit}`,
  )
}

/**
 * 打开小明的流式对话。
 *
 * 用 fetch + ReadableStream 而不是 EventSource：EventSource 只能发 GET，
 * 对话内容必须用 POST 带 body，所以只能自己解析 SSE。
 */
export function openChatStream(
  text: string,
  sessionKey: string,
  token: string,
  onDelta: (t: string) => void,
  onDone: () => void,
  onError: (m: string) => void
): AbortController {
  const ac = new AbortController()
  fetch('/api/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${token}`
    },
    body: JSON.stringify({ text, sessionKey }),
    signal: ac.signal
  })
    .then(async (resp) => {
      if (!resp.ok || !resp.body) {
        onError(`请求失败：HTTP ${resp.status}`)
        return
      }
      const reader = resp.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let buf = ''
      let eventName = ''

      for (;;) {
        const { done, value } = await reader.read()
        if (done) break
        buf += decoder.decode(value, { stream: true })

        // SSE 以空行分隔事件。要按行处理，不能整块 JSON.parse。
        let idx: number
        while ((idx = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, idx).replace(/\r$/, '')
          buf = buf.slice(idx + 1)
          if (line.startsWith('event:')) {
            eventName = line.slice(6).trim()
            continue
          }
          if (!line.startsWith('data:')) continue
          const raw = line.slice(5).trim()
          if (!raw) continue
          try {
            const obj = JSON.parse(raw)
            if (eventName === 'DELTA' && obj.text) onDelta(obj.text as string)
            else if (eventName === 'ERROR') onError(String(obj.message ?? '未知错误'))
          } catch {
            // 半包或非 JSON 帧，跳过即可，不要因此中断整个流
          }
        }
      }
      onDone()
    })
    .catch((e: Error) => {
      if (e.name !== 'AbortError') onError(e.message)
    })
  return ac
}
