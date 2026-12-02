import http from './index'

/** 白名单成员。 */
export interface ChannelUser {
  id: number
  channelId: number
  externalUserId: string
  displayName: string | null
  userId: number | null
  allowed: number
  note: string | null
}

/** 渠道会话。identitySource 是本系统诚实性的关键字段。 */
export interface ChannelSession {
  id: number
  channelId: number
  sessionKey: string
  externalUserId: string
  userId: number | null
  status: string
  title: string | null
  messageCount: number
  lastMessageAt: string | null
  /** IDENTIFIED = 真拿到发送者标识；INFERRED = 按默认用户推断 */
  identitySource: string
}

export interface ChannelMessage {
  id: number
  sessionId: number
  direction: string
  externalMsgId: string | null
  contentType: string
  content: string | null
  truncated: number
  sendStatus: string
  sendError: string | null
  createdAt: string
}

export interface ChannelOverview {
  configured: boolean
  channelKey?: string
  displayName?: string
  channelType?: string
  gatewayUrl?: string
  /** NATIVE = 自研 iLink 直连；WECLAW = 外部网关 */
  transport?: string
  status?: string
  lastError?: string | null
  lastHeartbeatAt?: string | null
  allowUnknown?: boolean
  whitelistCount?: number
  whitelist?: ChannelUser[]
  sessions?: ChannelSession[]
  gatewayReachable?: boolean
  gatewayDetail?: string
}

export function getChannelOverview(channelKey?: string) {
  return http.get<ChannelOverview>('/channel', { params: { channelKey } })
}

export function checkChannel(channelKey?: string) {
  return http.post<{ reachable: boolean; detail: string }>('/channel/check', {}, { params: { channelKey } })
}

export function updateChannel(body: Record<string, unknown>, channelKey?: string) {
  return http.put('/channel', body, { params: { channelKey } })
}

export function listWhitelist(channelKey?: string) {
  return http.get<ChannelUser[]>('/channel/users', { params: { channelKey } })
}

export function addWhitelist(body: Record<string, unknown>, channelKey?: string) {
  return http.post<ChannelUser[]>('/channel/users', body, { params: { channelKey } })
}

export function setWhitelistAllowed(id: number, allowed: boolean) {
  return http.post<ChannelUser[]>(`/channel/users/${id}/allowed`, { allowed })
}

export function deleteWhitelist(id: number) {
  return http.delete<ChannelUser[]>(`/channel/users/${id}`)
}

/**
 * 把某个微信标识绑到系统账号上，传 null 解绑。
 *
 * 绑定之后，这个人发来的消息会用「他自己的小明」（自己的职责/性格/规则），
 * 而不是兜底身份 —— 解绑立即退回兜底，不需要重启。
 */
export function bindWhitelistUser(id: number, userId: number | null) {
  return http.post<ChannelUser[]>(`/channel/users/${id}/bind`, { userId })
}

export function listChannelSessions(channelKey?: string) {
  return http.get<ChannelSession[]>('/channel/sessions', { params: { channelKey } })
}

export function listChannelMessages(sessionId: number, limit = 100) {
  return http.get<ChannelMessage[]>(`/channel/sessions/${sessionId}/messages`, { params: { limit } })
}

export function sendChannelMessage(body: { to: string; text: string }, channelKey?: string) {
  return http.post<{ ok: boolean; queued: boolean; reason: string | null }>('/channel/send', body, {
    params: { channelKey }
  })
}
