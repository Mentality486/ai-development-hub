import http from './index'

/** 五层记忆的作用域。与后端 `Memory.SCOPE_*` 一一对应 */
export type MemoryScope = 'SYSTEM' | 'USER' | 'PROJECT' | 'AGENT' | 'TASK'

export type MemoryStatus = 'ACTIVE' | 'ARCHIVED'

/** 记忆来源：人工录入、Agent 自己写的、微信里说的、导入的 */
export type MemorySource = 'MANUAL' | 'AGENT' | 'CHANNEL' | 'IMPORT' | 'AUTO'

export interface Memory {
  id: number
  scope: MemoryScope
  scopeKey: string
  title: string
  content: string
  tags: string | null
  source: MemorySource
  importance: number
  status: MemoryStatus
  hitCount: number
  lastHitAt: string | null
  createdAt: string
  updatedAt: string
}

export interface MemoryQuery {
  scope?: MemoryScope | ''
  scopeKey?: string
  keyword?: string
  status?: MemoryStatus | ''
  page?: number
  /** 后端参数名是 size，不是 pageSize */
  size?: number
}

export interface MemoryListResult {
  items: Memory[]
  total: number
  page: number
  size: number
  /** 各作用域条数，用于页签上的数字 */
  distribution: Record<string, number>
  /** 后端给的中文标签，前端不自己维护一份，避免两处不一致 */
  scopeLabels: Record<string, string>
}

export interface MemoryPayload {
  scope: MemoryScope
  scopeKey?: string
  title: string
  content: string
  tags?: string
  source?: MemorySource
  importance?: number
}

/**
 * 「AI 实际会看到什么」的预览结果。
 *
 * 后端只回三样：拼好的文本、是否为空、字符数。
 */
export interface RecallPreview {
  text: string
  empty: boolean
  chars: number
}

export function listMemories(q: MemoryQuery) {
  return http.get<MemoryListResult>('/memories', { params: q })
}

export function getMemory(id: number) {
  return http.get<Memory>(`/memories/${id}`)
}

export function createMemory(body: MemoryPayload) {
  return http.post<Memory>('/memories', body)
}

export function updateMemory(id: number, body: MemoryPayload) {
  return http.put<Memory>(`/memories/${id}`, body)
}

/** 归档可逆，删除不可逆 —— 两个动作分开，混一起迟早点错 */
export function archiveMemory(id: number) {
  return http.post<void>(`/memories/${id}/archive`, {})
}

export function restoreMemory(id: number) {
  return http.post<void>(`/memories/${id}/restore`, {})
}

export function deleteMemory(id: number) {
  return http.delete<void>(`/memories/${id}`)
}

/**
 * 预览 AI 目前的记忆拼装结果。
 *
 * 这比列表页重要：列表是"库里有什么"，这里是"AI 实际会看到什么"。
 * 记忆加了几百条但每层只带 8 条、总篇幅还限 3000 字，
 * 不加这个预览用户会以为全都生效了。
 */
export function previewRecall(params: { userKey?: string; projectId?: number; agentKey?: string }) {
  return http.get<RecallPreview>('/memories/preview', { params })
}

/** 导出为 Markdown 附件下载（走浏览器直接跳转，带不上 axios 的 token，故由调用方拼 query） */
export const MEMORY_EXPORT_URL = '/api/memories/export'
