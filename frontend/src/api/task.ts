import http from './index'

/** 任务状态：与后端 TaskStatus 的十个常量一一对应。 */
export type TaskStatus =
  | 'CREATED'
  | 'ANALYZING'
  | 'WAITING_APPROVAL'
  | 'QUEUED'
  | 'RUNNING'
  | 'VERIFYING'
  | 'SUCCESS'
  | 'FAILED'
  | 'CANCELLED'
  | 'PAUSED'

export interface TaskView {
  id: number
  taskNo: string
  title: string
  rawRequirement: string
  taskType: string
  taskTypeLabel: string
  complexity: string
  complexityLabel: string
  status: TaskStatus
  statusLabel: string
  priority: number
  analysisSummary?: string | null
  /** 调度决策原因：为什么选了这个 Agent、为什么没选别的。需求强制要记录。 */
  dispatchReason?: string | null
  primaryAgentId?: number | null
  collaboratorAgentIds?: string | null
  worktreePath?: string | null
  branchName?: string | null
  resultSummary?: string | null
  errorMessage?: string | null
  buildResult?: string | null
  testResult?: string | null
  diffStat?: string | null
  /** 本地提交号。任务成功后改动落在任务分支的这个提交上，没有 push。 */
  commitSha?: string | null
  /** 工作区回收时间。回收后 worktreePath 指向的目录已经不在了。 */
  worktreeCleanedAt?: string | null
  startedAt?: string | null
  finishedAt?: string | null
  createdAt?: string | null
  retryCount: number
  maxRetry: number
}

export interface TaskStepView {
  id: number
  seq: number
  title: string
  description: string
  status: string
  dependsOn?: string | null
  outputSummary?: string | null
  errorMessage?: string | null
  runId?: number | null
}

export interface TaskAgentView {
  id: number
  agentId: number
  role: string
  status: string
  score?: number | null
  scoreDetail?: string | null
  sessionId?: number | null
}

export interface TaskLogView {
  id: number
  type: string
  level: string
  content: string
  time?: string | null
}

export interface TaskDetailView extends TaskView {
  steps: TaskStepView[]
  agents: TaskAgentView[]
  logs: TaskLogView[]
}

export interface TaskSummary {
  total: number
  today: number
  running: number
  byStatus: Record<string, number>
}

export interface DispatcherState {
  enabled: boolean
  pollIntervalMs: number
  stepTimeoutMs: number
  inFlight: number
}

export interface TaskListResult {
  items: TaskView[]
  summary: TaskSummary
  dispatcher: DispatcherState
}

export interface CreateTaskBody {
  requirement: string
  title?: string
  taskType?: string
  complexity?: string
  preferredAgentKey?: string
  cwd?: string
  projectId?: number
  requestId?: string
}

export function listTasks(status?: string, limit = 50): Promise<TaskListResult> {
  const q = new URLSearchParams()
  if (status) q.set('status', status)
  q.set('limit', String(limit))
  return http.get<TaskListResult>(`/tasks?${q.toString()}`)
}

export function getTask(taskNo: string): Promise<TaskDetailView> {
  return http.get<TaskDetailView>(`/tasks/${taskNo}`)
}

/**
 * 任务的交付物：改动清单、diff 全文、本地提交。
 *
 * `available=false` 是正常返回而不是错误——任务还没结束、或者工作区里
 * 本来就没有改动时都走这条，此时 `note` 说明原因。
 */
export interface TaskDeliveryView {
  available: boolean
  note?: string
  changedFiles?: string | null
  addedLines?: number | null
  deletedLines?: number | null
  diffTruncated?: boolean | null
  commitSha?: string | null
  commitMessage?: string | null
  committedAt?: string | null
  diff?: string | null
}

export function getTaskDelivery(taskNo: string): Promise<TaskDeliveryView> {
  return http.get<TaskDeliveryView>(`/tasks/${taskNo}/delivery`)
}

export function createTask(body: CreateTaskBody): Promise<TaskDetailView> {
  return http.post<TaskDetailView>('/tasks', body)
}

export function cancelTask(taskNo: string): Promise<unknown> {
  return http.post(`/tasks/${taskNo}/cancel`)
}

export function pauseTask(taskNo: string): Promise<unknown> {
  return http.post(`/tasks/${taskNo}/pause`)
}

export function resumeTask(taskNo: string): Promise<unknown> {
  return http.post(`/tasks/${taskNo}/resume`)
}

export function retryTask(taskNo: string): Promise<unknown> {
  return http.post(`/tasks/${taskNo}/retry`)
}

/** 状态 → Element Plus 的 tag 类型。终态与进行中在视觉上要一眼分得开。 */
export function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  switch (status) {
    case 'SUCCESS':
      return 'success'
    case 'FAILED':
      return 'danger'
    case 'CANCELLED':
      return 'info'
    case 'RUNNING':
    case 'VERIFYING':
      return 'primary'
    case 'QUEUED':
    case 'PAUSED':
    case 'WAITING_APPROVAL':
      return 'warning'
    default:
      return 'info'
  }
}

/** 是否还在推进中（列表页据此决定是否自动刷新）。 */
export function isActive(status: string): boolean {
  return ['CREATED', 'ANALYZING', 'QUEUED', 'RUNNING', 'VERIFYING'].includes(status)
}
