import http from './index'

/** Agent 视图对象，字段与后端 AgentController.toView 一致。 */
export interface AgentView {
  id: number
  agentKey: string
  displayName: string
  agentType: string
  executablePath: string
  version: string | null
  model: string | null
  protocol: string
  acpCommand: string | null
  acpAdapterPath: string | null
  status: string
  statusLabel: string
  dispatchable: boolean
  authStatus: string
  authMethod: string | null
  maxConcurrency: number
  currentSessions: number
  successCount: number
  failCount: number
  successRate: number | null
  workDir: string | null
  lastHeartbeatAt: string | null
  lastCheckedAt: string | null
  lastError: string | null
  enabled: boolean
}

export interface AgentSummary {
  total: number
  dispatchable: number
  byStatus: Record<string, number>
  currentSessions: number
  maxSessions: number
}

export interface Capability {
  id: number
  agentId: number
  capabilityCode: string
  capabilityName: string
  weight: number
  supported: boolean
}

export interface StatusHistory {
  id: number
  agentId: number
  fromStatus: string | null
  toStatus: string
  reason: string | null
  detail: string | null
  createdAt: string
}

export interface DiscoveryOutcome {
  agentKey: string
  status: string
  error: string | null
  checks: string[]
}

export interface CapabilityMatrixRow {
  capabilityCode: string
  capabilityName: string
  agents: Record<string, number>
}

export function listAgents() {
  return http.get<{ items: AgentView[]; summary: AgentSummary }>('/agents')
}

export function getAgent(id: number) {
  return http.get<AgentView & { capabilities: Capability[]; history: StatusHistory[] }>(`/agents/${id}`)
}

export function discoverAgents() {
  return http.post<DiscoveryOutcome[]>('/agents/discover')
}

export function healthCheck(id: number) {
  return http.post<DiscoveryOutcome>(`/agents/${id}/health-check`)
}

export function getCapabilities(id: number) {
  return http.get<Capability[]>(`/agents/${id}/capabilities`)
}

export function getCapabilityMatrix() {
  return http.get<CapabilityMatrixRow[]>('/agents/capabilities/matrix')
}

export function updateWeight(agentId: number, capabilityId: number, weight: number) {
  return http.put<void>(`/agents/${agentId}/capabilities/${capabilityId}`, { weight })
}

export function setAgentEnabled(id: number, enabled: boolean) {
  return http.post<void>(`/agents/${id}/enabled`, { enabled })
}
