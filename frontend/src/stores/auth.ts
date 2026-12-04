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
  /** 我那个 AI 总管的名字。取不到时前端用中性文案，不写死「小明」。 */
  aiName?: string | null
  /** 是不是团队长：能看到全团队的项目、成员与接入点。 */
  teamLead?: boolean
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem('aihub_token') || '')
  const username = ref(localStorage.getItem('aihub_user') || '')
  const userId = ref<number | null>(Number(localStorage.getItem('aihub_uid')) || null)
  const roleCodes = ref<string[]>([])
  const permissions = ref<string[]>([])
  const admin = ref(false)
  const mustChangePassword = ref(false)
  /** 我那个 AI 总管的名字。'' 表示还没拉到或没有。 */
  const aiName = ref('')
  /**
   * 是不是团队长。
   *
   * <p>用它来控制"团队共用接入点"这个开关是否显示。这只是界面便利，
   * 真正拦人的是后端 —— 前端藏起来不等于后端不校验。
   */
  const teamLead = ref(false)
  /** 拉过一次 /users/me 没有 —— 页面别在拿到结果前就判定"没权限"而闪一下。 */
  const meLoaded = ref(false)

  const isAdmin = computed(() => admin.value)

  /**
   * 菜单与页面上该怎么称呼这个 AI。
   *
   * 兜底是「你的 AI」而不是「小明」：写死一个名字，改了名的人打开菜单
   * 还是看到「跟小明说话」，会以为改名没生效。中性文案在任何情况下都不算错。
   */
  const aiLabel = computed(() => aiName.value || '你的 AI')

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
      aiName.value = me.aiName || ''
      teamLead.value = !!me.teamLead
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
    aiName.value = ''
    teamLead.value = false
    meLoaded.value = false
    localStorage.removeItem('aihub_token')
    localStorage.removeItem('aihub_user')
    localStorage.removeItem('aihub_uid')
  }

  return {
    token, username, userId, roleCodes, permissions, admin, isAdmin,
    mustChangePassword, aiName, aiLabel, meLoaded, teamLead, can, loadMe, login, logout
  }
})
