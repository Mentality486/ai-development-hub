import http from './index'

export interface HubUser {
  id: number
  username: string
  displayName?: string
  phone?: string
  remark?: string
  status: 'ACTIVE' | 'DISABLED'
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
}

/** 注意：http 的 baseURL 已经是 /api，路径不能再带 /api 前缀。 */
export const listUsers = () => http.get<HubUser[]>('/users')
export const getUser = (id: number) => http.get<HubUser>(`/users/${id}`)

export const createUser = (body: {
  username: string
  password: string
  displayName?: string
  phone?: string
  remark?: string
  roleCodes: string[]
}) => http.post('/users', body)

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
