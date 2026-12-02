import http from './index'

/** 审批单。 */
export interface Approval {
  id: number
  approvalNo: string
  taskId: number | null
  taskNo: string | null
  runId: number | null
  projectId: number | null
  requestType: string
  title: string
  detail: string | null
  riskLevel: string
  matchedRule: string | null
  requesterType: string
  requester: string | null
  status: string
  dedupKey: string | null
  expireAt: string | null
  decidedBy: string | null
  decidedAt: string | null
  decisionNote: string | null
  createdAt: string
  updatedAt: string
}

export interface ApprovalAction {
  id: number
  approvalId: number
  action: string
  operator: string | null
  note: string | null
  fromStatus: string | null
  toStatus: string | null
  createdAt: string
}

export interface ApprovalList {
  items: Approval[]
  pendingCount: number
  statusLabels: Record<string, string>
}

export interface ApprovalDetail {
  approval: Approval
  actions: ApprovalAction[]
  expiredByTime: boolean
}

export function listApprovals(status?: string, limit = 50) {
  return http.get<ApprovalList>('/approvals', { params: { status, limit } })
}

export function getApproval(id: number) {
  return http.get<ApprovalDetail>(`/approvals/${id}`)
}

export function approveApproval(id: number, note?: string) {
  return http.post<Approval>(`/approvals/${id}/approve`, { note })
}

export function rejectApproval(id: number, note?: string) {
  return http.post<Approval>(`/approvals/${id}/reject`, { note })
}

export function cancelApproval(id: number, note?: string) {
  return http.post<Approval>(`/approvals/${id}/cancel`, { note })
}

export function createApproval(body: Record<string, unknown>) {
  return http.post<Approval>('/approvals', body)
}

export function pendingApprovalCount() {
  return http.get<number>('/approvals/pending-count')
}
