import http from './index'

/** 一次执行。字段与后端 AgentRunViews.RunView 对齐。 */
export interface RunView {
  runNo: string
  agentKey: string
  status: string
  statusLabel: string
  prompt: string
  output: string | null
  stopReason: string | null
  error: string | null
  inputTokens: number | null
  outputTokens: number | null
  totalTokens: number | null
  filesChanged: number | null
  addedLines: number | null
  deletedLines: number | null
  outOfBoundFiles: string | null
  startedAt: string | null
  finishedAt: string | null
  durationMs: number | null
}

/** 一条执行日志。kind 见后端 AgentRunLog 的八种常量。 */
export interface RunLogView {
  seq: number
  kind: string
  content: string
  at: string | null
}

export interface SessionView {
  sessionKey: string
  agentKey: string
  acpSessionId: string
  cwd: string
  model: string | null
  mode: string | null
  status: string
  statusLabel: string
  runCount: number
  title: string | null
  createdAt: string | null
}

export interface RunSummary {
  total: number
  running: number
  success: number
  failed: number
  /** 成功/失败只算终态，取消与超时各算各的 */
  cancelled: number
  timeout: number
}

/** 一步执行：只给 Agent、目录、指令。会话由后端自动复用或新建。 */
export function execAgent(payload: { agentKey: string; cwd: string; prompt: string }) {
  return http.post<RunView>('/agent-runs/exec', payload)
}

export function listRuns(limit = 50) {
  return http.get<RunView[]>('/agent-runs/list', { params: { limit } })
}

export function getRun(runNo: string) {
  return http.get<RunView>(`/agent-runs/${runNo}`)
}

export function getRunLogs(runNo: string) {
  return http.get<RunLogView[]>(`/agent-runs/${runNo}/logs`)
}

export function cancelRun(runNo: string) {
  return http.post<null>(`/agent-runs/${runNo}/cancel`)
}

export function getRunSummary() {
  return http.get<RunSummary>('/agent-runs/summary')
}

/**
 * 订阅实时日志。
 *
 * <p>用 EventSource 而不是 WebSocket：单向推送、断线自动重连、天然走 GET，
 * 后端已经把已有日志先回放一遍，刷新页面不会丢前半截。
 * 注意 EventSource 不能自定义 header，所以 token 走 query —— 后端对此做了放行。
 */
export function openRunStream(runNo: string, token: string): EventSource {
  const url = `/api/agent-runs/${runNo}/stream?token=${encodeURIComponent(token)}`
  return new EventSource(url)
}
