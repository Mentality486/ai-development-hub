import http from './index'

/** 告警级别，后端只发这三种 */
export type AlertLevel = 'CRITICAL' | 'WARN' | 'INFO'

/**
 * 一条告警。`hint` 是必须带的：只说"有 Agent 异常"用户不知道该做什么，
 * 那条告警会和几百条日志一样被无视。
 */
export interface Alert {
  level: AlertLevel
  kind: string
  message: string
  hint: string
}

export interface AgentSummary {
  total: number
  byStatus: Record<string, number>
  dispatchable: number
  busy: number
  error: number
  offline: number
  /** `current` 是正在跑的会话总数，`max` 是并发上限之和 */
  sessions: { current: number; max: number }
  successRate: { success: number; fail: number; percent: number | null }
  rows: AgentRow[]
}

export interface AgentRow {
  agent_key: string
  display_name: string
  status: string
  model: string | null
  model_override: string | null
  current_sessions: number | null
  max_concurrency: number | null
  last_heartbeat_at: string | null
  last_error: string | null
}

export interface TaskStats {
  byStatus: Record<string, number>
  total: number
  today: number
  running: number
  queued: number
  failed: number
  success: number
  daily: Array<{ day: string; total: number; success: number; failed: number }>
  recent: TaskRow[]
}

export interface TaskRow {
  task_no: string
  title: string
  status: string
  task_type: string | null
  complexity: string | null
  started_at: string | null
  finished_at: string | null
  error_message: string | null
}

export interface RunStats {
  running: number
  today: number
  total: number
  failedToday: number
  /** 状态 SUCCESS 但 output 为空 —— 等于白跑一次 */
  emptyOutputToday: number
  avgDurationMs: number | null
  tokensToday: number | null
  recent: Array<Record<string, unknown>>
}

export interface ApprovalStats {
  pending: number
  /** 待办里风险为 HIGH/CRITICAL 的 */
  critical: number
  today: number
  expiringSoon: number
}

export interface ChannelStats {
  total: number
  online: number
  messagesToday: number
  inboundToday: number
  outboundToday: number
  unansweredToday: number
  rows: Array<Record<string, unknown>>
}

export interface MemoryStats {
  byScope: Record<string, number>
  active: number
  archived: number
  totalHits: number | null
}

export interface Overview {
  generatedAt: string
  agents: AgentSummary
  tasks: TaskStats
  runs: RunStats
  approvals: ApprovalStats
  channels: ChannelStats
  /** 键名是 memory 不是 memories，跟后端保持一致 */
  memory: MemoryStats
  alerts: Alert[]
}

/** 首页总览：一次拿全，前端只发一个请求。 */
export function getOverview() {
  return http.get<Overview>('/monitor/overview')
}

export function getAgentStats() {
  return http.get<{ summary: AgentSummary; rows: AgentRow[] }>('/monitor/agents')
}

export function getTaskRows(status?: string, limit = 20) {
  return http.get<{ summary: TaskStats; rows: TaskRow[] }>('/monitor/tasks', {
    params: { status, limit }
  })
}

/** 只取告警。首页顶部横幅轮询用这个，比整个 overview 轻 */
export function getAlerts() {
  return http.get<Alert[]>('/monitor/alerts')
}
