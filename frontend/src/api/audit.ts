import http from './index'

/** 与后端 `AuditLog.ACTION_*` 一一对应 */
export type AuditAction =
  | 'CREATE' | 'UPDATE' | 'DELETE' | 'EXECUTE'
  | 'APPROVE' | 'REJECT' | 'CANCEL' | 'RETRY'
  | 'LOGIN' | 'LOGOUT' | 'EXPORT'

export type AuditResult = 'SUCCESS' | 'FAILED' | 'DENIED'

export type AuditTargetType =
  | 'TASK' | 'AGENT' | 'PROJECT' | 'CHANNEL' | 'MEMORY'
  | 'APPROVAL' | 'PROVIDER' | 'IDENTITY' | 'USER' | 'RUNTIME'

export type AuditSource = 'WEB' | 'API' | 'WECHAT' | 'SYSTEM' | 'SCHEDULER'

export interface AuditLog {
  id: number
  operator: string
  operatorId: number | null
  action: AuditAction
  targetType: AuditTargetType | null
  targetId: string | null
  summary: string
  detail: string | null
  result: AuditResult
  failReason: string | null
  source: AuditSource
  ip: string | null
  userAgent: string | null
  requestId: string | null
  durationMs: number | null
  createdAt: string
}

export interface AuditQuery {
  operator?: string
  action?: AuditAction | ''
  targetType?: AuditTargetType | ''
  targetId?: string
  result?: AuditResult | ''
  keyword?: string
  from?: string
  to?: string
  /** 便捷参数：只看某一天，后端换算成 from/to，前端不用自己算时区 */
  date?: string
  page?: number
  size?: number
}

export interface AuditListResult {
  items: AuditLog[]
  total: number
  page: number
  size: number
  /** 当前页出现过的操作人，做"按人筛"的快捷下拉 */
  operators: string[]
  /** 中文标签由后端给，前端不另维护一份字典 */
  actionLabels: Record<string, string>
  targetLabels: Record<string, string>
  resultLabels: Record<string, string>
}

/**
 * 「被拒最多」的一行。
 *
 * 后端按 `operator + target_type + action` 分组，所以三个字段都可能为 null
 * （比如系统发起的拒绝没有 operator）—— 显示时不能假设非空。
 */
export interface TopDenied {
  operator: string | null
  targetType: string | null
  action: string | null
  /** SQL 里 `COUNT(*) AS v`，字段名就是 v */
  v: number
}

export interface AuditOverview {
  days: number
  total: number
  byResult: Record<string, number>
  byAction: Record<string, number>
  /** 被拒最多的几项，安全审计最该先看这个 */
  topDenied: TopDenied[]
  actionLabels: Record<string, string>
  targetLabels: Record<string, string>
  resultLabels: Record<string, string>
}

export function listAudit(q: AuditQuery) {
  return http.get<AuditListResult>('/audit', { params: q })
}

export function getAudit(id: number) {
  return http.get<AuditLog>(`/audit/${id}`)
}

export function auditOverview(days = 7) {
  return http.get<AuditOverview>('/audit/overview', { params: { days } })
}
