import http from './index'

/** 登录状态。 */
export interface LoginStatus {
  loggedIn: boolean
  botId?: string
  baseUrl?: string
  status?: string
  lastPollAt?: string | null
  lastError?: string | null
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
}

export function getLoginStatus() {
  return http.get<LoginStatus>('/channel/login/status')
}

export function startLogin() {
  return http.post<LoginStart>('/channel/login/start', {})
}

export function pollLogin(loginId: string) {
  return http.get<LoginPoll>('/channel/login/poll', { params: { loginId } })
}

export function logoutWeChat() {
  return http.post<void>('/channel/login/logout', {})
}

export function getPollerStatus() {
  return http.get<PollerStatus>('/channel/login/poller')
}

export function togglePoller(start: boolean) {
  return http.post<{ running: boolean }>('/channel/login/poller', {}, { params: { start } })
}
