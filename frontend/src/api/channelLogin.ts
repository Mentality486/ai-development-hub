import http from './index'

/** 登录状态。 */
export interface LoginStatus {
  loggedIn: boolean
  botId?: string
  baseUrl?: string
  status?: string
  lastPollAt?: string | null
  lastError?: string | null
  /** 这个状态属于哪个号（多微信号时用来确认拿到的是哪一个） */
  channelKey?: string
}

/** 发起登录的返回。qrcodeImage 可能是图片内容也可能是 URL，前端两种都要能显示。 */
export interface LoginStart {
  loginId: string
  qrcode: string
  /** 服务端画好的 PNG data URI */
  qrcodeImage: string | null
  /** 二维码原文（liteapp URL），画图失败时降级用 */
  qrcodeContent?: string | null
  status: string
  channelKey?: string
  channelId?: number
}

export interface LoginPoll {
  loginId: string
  status: string
  error?: string | null
  botId?: string
  baseUrl?: string
}

export interface PollerStatus {
  running: boolean
  credentialCount: number
  credential?: string
  /** 真正在跑几条轮询线程 = 当前接了几个月号 */
  workerCount?: number
  credentials?: string[]
}

export function getLoginStatus(channelKey?: string) {
  return http.get<LoginStatus>('/channel/login/status', { params: { channelKey } })
}

/**
 * 发起扫码登录。
 *
 * 多微信号时必须传 channelKey，否则会登录到默认渠道 ——
 * 那会让第二个号扫完码之后把第一个号顶掉（同一渠道只保留一个机器人）。
 */
export function startLogin(channelKey?: string) {
  return http.post<LoginStart>('/channel/login/start', { channelKey })
}

export function pollLogin(loginId: string) {
  return http.get<LoginPoll>('/channel/login/poll', { params: { loginId } })
}

export function logoutWeChat(channelKey?: string) {
  return http.post<void>('/channel/login/logout', { channelKey })
}

export function getPollerStatus() {
  return http.get<PollerStatus>('/channel/login/poller')
}

export function togglePoller(start: boolean) {
  return http.post<{ running: boolean }>('/channel/login/poller', {}, { params: { start } })
}
