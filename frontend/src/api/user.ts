import http from './index'

export interface HubUser {
  id: number
  username: string
  displayName?: string
  phone?: string
  remark?: string
  status: 'ACTIVE' | 'DISABLED'
  /** 是否团队长：能看到团队全部成员与全部项目。后端 V23 起才有这个字段。 */
  teamLead?: boolean
  mustChangePassword: boolean
  lastLoginAt?: string
  createdAt?: string
  roleCodes: string[]
  roleNames: string[]
}

export interface HubRole {
  id: number
  code: string
  name: string
  description?: string
  builtin: boolean
  userCount: number
  permissions: string[]
}

export interface HubPermission {
  id: number
  code: string
  name: string
  type: 'MENU' | 'ACTION'
  sort: number
}

export interface Me {
  id: number
  username: string
  roleCodes: string[]
  permissions: string[]
  admin: boolean
  /** 团队长。前端据此决定「用户与角色」页是列全团队还是只列自己。 */
  teamLead?: boolean
}

/** 选人下拉用的精简用户：只有 id / 账号 / 姓名 / 是否团队长，任何登录用户都能拿到。 */
export interface PickableUser {
  id: number
  username: string
  displayName?: string
  teamLead?: boolean
}

/** 注意：http 的 baseURL 已经是 /api，路径不能再带 /api 前缀。 */
export const listUsers = () => http.get<HubUser[]>('/users')

/**
 * 选人用：返回系统里的所有人，不受可见范围裁剪。
 *
 * 与 listUsers() 的差别是用途：「项目负责人」「绑定微信」这些下拉要能选到同事，
 * 而 listUsers() 对普通成员只返回他自己 —— 于是下拉里一个人都没有。
 */
export const listUserPicker = () => http.get<PickableUser[]>('/users/picker')
export const getUser = (id: number) => http.get<HubUser>(`/users/${id}`)

export const createUser = (body: {
  username: string
  password: string
  displayName?: string
  phone?: string
  remark?: string
  roleCodes: string[]
  /**
   * 这个账号的 AI 总管叫什么。留空则由后端按顺序表挑一个空闲名字
   * （小北、小满……），用户登录后可以自己改。
   */
  aiName?: string
}) => http.post<{ id: number; username: string; aiName: string | null }>('/users', body)

export const updateUser = (id: number, body: {
  displayName?: string
  phone?: string
  remark?: string
  roleCodes?: string[]
}) => http.put(`/users/${id}`, body)

export const setUserStatus = (id: number, active: boolean) =>
  http.post(`/users/${id}/status`, { active })

export const resetUserPassword = (id: number) =>
  http.post<{ username: string; tempPassword: string }>(`/users/${id}/reset-password`)

export const deleteUser = (id: number) => http.delete(`/users/${id}`)

/**
 * 设为 / 取消团队长。
 *
 * 单独一个接口而不是并进 updateUser：这是授权变更，不是改备注。
 * 混进资料表单里，一次手滑保存就把一个人的可见范围放大到全团队，
 * 而页面上只体现为一个勾选框。
 */
export const setUserTeamLead = (id: number, teamLead: boolean) =>
  http.post(`/users/${id}/team-lead`, { teamLead })

export const changeOwnPassword = (oldPassword: string, newPassword: string) =>
  http.post('/users/change-password', { oldPassword, newPassword })

export const listRoles = () => http.get<HubRole[]>('/users/roles')

export const createRole = (body: {
  code: string
  name: string
  description?: string
  permissions: string[]
}) => http.post('/users/roles', body)

export const updateRole = (id: number, body: {
  name: string
  description?: string
  permissions?: string[]
}) => http.put(`/users/roles/${id}`, body)

export const deleteRole = (id: number) => http.delete(`/users/roles/${id}`)

export const listPermissions = () => http.get<HubPermission[]>('/users/permissions')

export const getMe = () => http.get<Me>('/users/me')
