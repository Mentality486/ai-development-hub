import http from './index'

/** Agent 视图对象，字段与后端 AgentController.toView 一致。 */
export interface AgentView {
  id: number
  agentKey: string
  displayName: string
  agentType: string
  executablePath: string
  version: string | null
  /** 上次探测到的实际模型（只读） */
  model: string | null
  /** 用户为该 Agent 单独指定的模型，null 表示跟随全局默认 */
  modelOverride: string | null
  /** 下次执行真正会用的模型 */
  effectiveModel: string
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
  /** STRICT / STANDARD / TRUSTED：决定这个 Agent 的哪些动作还需要人点一下 */
  trustLevel: 'STRICT' | 'STANDARD' | 'TRUSTED'
  /** 档位中文名（严格 / 标准 / 信任），由后端给，避免前端再维护一份字典 */
  trustLevelLabel: string
}

export interface AgentSummary {
  total: number
  dispatchable: number
  /** 已停用的数量。停用不等于离线，两者要分开看。 */
  disabled: number
  byStatus: Record<string, number>
  currentSessions: number
  maxSessions: number
}

/** 可切换的模型。modelId 是真实 API 模型 ID，displayName 给人看。 */
export interface ModelOption {
  provider: string
  modelId: string
  displayName: string
  note: string | null
}

/** 启用/停用的返回。启用会顺带做一次检查，所以带回结论与取证链。 */
export interface EnabledResult {
  enabled: boolean
  status?: string
  error?: string | null
  checks?: string[]
}

/** 切模型的返回，三个字段分别对应"我指定的""实际生效的""Agent 标识"。 */
export interface ModelSwitchResult {
  agentKey: string
  modelOverride: string | null
  model: string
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
  return http.post<EnabledResult>(`/agents/${id}/enabled`, { enabled })
}

/** 可选模型清单 + 全局默认。 */
export function listModelOptions() {
  return http.get<{ items: ModelOption[]; defaultModel: string }>('/agents/models')
}

/**
 * 给单个 Agent 换模型。传 null 表示恢复"跟随全局默认"。
 * 后端会重建该 Agent 的 ACP 进程，否则新模型不生效。
 */
export function setAgentModel(id: number, model: string | null) {
  return http.post<ModelSwitchResult>(`/agents/${id}/model`, { model })
}

/**
 * 改信任级别。
 *
 * 这个开关决定"哪些动作还需要人点一下"，调高等于降低监管，
 * 所以后端会单独记一条审计。
 */
export function setAgentTrustLevel(id: number, trustLevel: string) {
  return http.post<{ agentKey: string; trustLevel: string; trustLevelLabel: string }>(
    `/agents/${id}/trust-level`,
    { trustLevel },
  )
}
