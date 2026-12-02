import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import http from '@/api'

interface LoginResult {
  token: string
  tokenType: string
  expiresIn: number
  user: { id: number; username: string; displayName: string }
}

/** GET /api/users/me 的返回。登录后与刷新页面时都会拉一次。 */
interface MeResult {
  id: number
  username: string
  displayName?: string
  roleCodes: string[]
  permissions: string[]
  admin: boolean
  mustChangePassword?: boolean
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem('aihub_token') || '')
  const username = ref(localStorage.getItem('aihub_user') || '')
  const userId = ref<number | null>(Number(localStorage.getItem('aihub_uid')) || null)
  const roleCodes = ref<string[]>([])
  const permissions = ref<string[]>([])
  const admin = ref(false)
  const mustChangePassword = ref(false)
  /** 拉过一次 /users/me 没有 —— 页面别在拿到结果前就判定"没权限"而闪一下。 */
  const meLoaded = ref(false)

  const isAdmin = computed(() => admin.value)

  /** 有没有某个权限点。ADMIN 一律放行（与后端 UserService.hasPermission 一致）。 */
  function can(code: string): boolean {
    return admin.value || permissions.value.includes(code)
  }

  /**
   * 拉当前登录人的权限。
   * 失败时不清空已有值 —— 网络抖一下就把菜单全隐藏掉，比显示多了更让人困惑。
   */
  async function loadMe(): Promise<void> {
    if (!token.value) return
    try {
      const me = await http.get<MeResult>('/users/me')
      userId.value = me.id
      roleCodes.value = me.roleCodes || []
      permissions.value = me.permissions || []
      admin.value = !!me.admin
      mustChangePassword.value = !!me.mustChangePassword
      if (me.displayName) {
        username.value = me.displayName
        localStorage.setItem('aihub_user', me.displayName)
      }
      localStorage.setItem('aihub_uid', String(me.id))
      meLoaded.value = true
    } catch {
      // 静默：请求拦截器已处理 401 跳登录，其它错误不该把页面打崩
    }
  }

  async function login(user: string, password: string) {
    const data = await http.post<LoginResult>('/auth/login', { username: user, password })
    token.value = data.token
    username.value = data.user.displayName || data.user.username
    userId.value = data.user.id
    localStorage.setItem('aihub_token', data.token)
    localStorage.setItem('aihub_user', username.value)
    localStorage.setItem('aihub_uid', String(data.user.id))
    await loadMe()
  }

  function logout() {
    token.value = ''
    username.value = ''
    userId.value = null
    roleCodes.value = []
    permissions.value = []
    admin.value = false
    mustChangePassword.value = false
    meLoaded.value = false
    localStorage.removeItem('aihub_token')
    localStorage.removeItem('aihub_user')
    localStorage.removeItem('aihub_uid')
  }

  return {
    token, username, userId, roleCodes, permissions, admin, isAdmin,
    mustChangePassword, meLoaded, can, loadMe, login, logout
  }
})
