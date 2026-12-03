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

/**
 * 被白名单拒掉的一条来信。
 *
 * 同渠道同标识只会有一行（hit_count 累加），不然后台会被一个人的连环
 * 试探刷满，真正需要处理的新陌生人反而被埋掉。
 */
export interface ChannelReject {
  id: number
  channelId: number
  externalUserId: string
  content: string | null
  reason: string | null
  hitCount: number
  firstAt: string
  lastAt: string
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

/**
 * 一个微信号（渠道），就是 hub_channel 的一条记录。
 *
 * 多个微信号 = 多条记录：各自独立扫码登录、各自一条轮询线程，互不影响。
 * ownerUserId 表示这个号归谁用 —— 该号收到的消息默认用那个人的 AI 总管回复。
 */
export interface ChannelItem {
  id: number
  channelKey: string
  displayName: string | null
  transport: string
  status: string
  enabled: number
  isDefault: boolean
  ownerUserId: number | null
  lastError: string | null
  lastHeartbeatAt: string | null
  whitelistCount: number
  /** 这个号是否已经扫码登录过（有启用的凭据） */
  loggedIn: boolean
  botId: string | null
  lastPollAt: string | null
}

export function getChannelOverview(channelKey?: string) {
  return http.get<ChannelOverview>('/channel', { params: { channelKey } })
}

/** 所有微信号。多个号时靠它区分「登录到哪一个」。 */
export function listChannels() {
  return http.get<ChannelItem[]>('/channel/channels')
}

/** 新建一个微信号（还没登录，登录后才真正接上）。 */
export function createChannel(body: { displayName: string; ownerUserId?: number | null }) {
  return http.post<{ id: number; channelKey: string; displayName: string }>('/channel/channels', body)
}

/** 把这个微信号归给某个系统账号：该号收到的消息默认用这个人的 AI 总管回复。 */
export function setChannelOwner(id: number, ownerUserId: number | null) {
  return http.post<void>(`/channel/channels/${id}/owner`, { ownerUserId })
}

/** 停用/启用一个微信号。停用后轮询线程会自动回收。 */
export function setChannelEnabled(id: number, enabled: boolean) {
  return http.post<void>(`/channel/channels/${id}/enabled`, { enabled })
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

/**
 * 最近被白名单拒掉的来信。
 *
 * 这是**唯一**能看到"发消息那人标识"的地方：拒绝发生在建会话之前，
 * 被拒的消息进不了 hub_message，所以「会话」页里查不到。
 */
export function listChannelRejects(channelKey?: string, limit = 20) {
  return http.get<ChannelReject[]>('/channel/rejects', { params: { channelKey, limit } })
}

/** 清被拒记录。传 externalUserId 只清那一条，不传清整个渠道。 */
export function clearChannelRejects(channelKey?: string, externalUserId?: string) {
  return http.delete<number>('/channel/rejects', { params: { channelKey, externalUserId } })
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
