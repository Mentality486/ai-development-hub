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
  /**
   * 近 7 天每天的任务数。
   * `date` 与 `day` 是同一个值的两个名字（date 给表格类展示用，day 给图表用），
   * 后端为了兼容两边的取法都给了；新增代码统一读 `day`。
   */
  daily: Array<{ date: string; day: string; count: number; total: number; success: number; failed: number }>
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

/** 自检项的三种状态。bad 才会让 ready 变 false */
export type CheckLevel = 'ok' | 'warn' | 'bad'

/**
 * 一项自检结果。
 *
 * `fix` 是这个接口存在的意义：只说"数据库连不上"，用户还是要去翻文档。
 * 每条非 ok 的项都带一句具体动作，照着做就能好。
 */
export interface CheckItem {
  name: string
  level: CheckLevel
  detail: string
  fix: string | null
}

export interface SelfCheckReport {
  ready: boolean
  okCount: number
  warnCount: number
  badCount: number
  items: CheckItem[]
}

/** 启动自检：回答"现在到底能不能干活"。WSL 重启后第一时间该看的就是它 */
export function getSelfCheck() {
  return http.get<SelfCheckReport>('/monitor/self-check')
}
