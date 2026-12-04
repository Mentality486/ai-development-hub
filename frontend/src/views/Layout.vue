<template>
  <el-container class="layout">
    <el-aside :width="asideWidth" class="aside" :class="{ 'is-collapsed': collapsed }">
      <div class="brand" @click="collapsed = !collapsed">
        <span class="brand__mark">中</span>
        <span v-if="!collapsed" class="brand__text">
          <b>AI 研发中枢</b>
          <i>AI Development Hub</i>
        </span>
      </div>

      <el-scrollbar class="nav-scroll">
        <!--
          菜单按"我在干什么"分组，而不是按模块罗列。
          改造前是 17 个平级条目一气排到底：找「能力配置」要从头扫到尾，
          而且「执行台」和「Agent 管理」摆在一起，看不出前者是后者的下钻。
        -->
        <el-menu
          :default-active="route.path"
          :collapse="collapsed"
          :collapse-transition="false"
          router
          class="nav"
        >
          <template v-for="group in visibleGroups" :key="group.title">
            <div v-if="!collapsed" class="nav__group">{{ group.title }}</div>
            <div v-else class="nav__divider" />
            <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <template #title>
                <span class="nav__label">{{ menuLabel(item) }}</span>
                <!--
                  待审批数挂在「审批中心」这个条目上。
                  只有数 >0 时才出现：常驻一个 0 会被当成装饰，等真有单子时反而看不见。
                -->
                <span v-if="item.path === '/approvals' && pendingCount > 0" class="nav__badge">
                  {{ pendingCount > 99 ? '99+' : pendingCount }}
                </span>
              </template>
            </el-menu-item>
          </template>
        </el-menu>
      </el-scrollbar>

      <div class="aside__foot">
        <button class="collapse-btn" :title="collapsed ? '展开侧栏' : '收起侧栏'" @click="collapsed = !collapsed">
          <el-icon><component :is="collapsed ? Expand : Fold" /></el-icon>
        </button>
      </div>
    </el-aside>

    <el-container class="main-wrap">
      <el-header class="header">
        <div class="header__left">
          <span class="header__title">{{ pageTitle }}</span>
          <span v-if="pageDesc" class="header__desc">{{ pageDesc }}</span>
        </div>
        <div class="header__right">
          <el-tooltip v-if="healthText" :content="healthText" placement="bottom">
            <span class="health" :class="`health--${healthTone}`">
              <i class="health__dot" />
              {{ healthLabel }}
            </span>
          </el-tooltip>
          <el-divider direction="vertical" />
          <el-tag v-if="auth.roleCodes.length" size="small" effect="plain" type="info">{{ roleText }}</el-tag>
          <div class="user">
            <span class="user__avatar">{{ (auth.username || '?').slice(0, 1).toUpperCase() }}</span>
            <span class="user__name">{{ auth.username }}</span>
          </div>
          <el-button text class="header__logout" @click="logout">退出</el-button>
        </div>
      </el-header>

      <el-main class="main">
        <router-view v-slot="{ Component }">
          <component :is="Component" class="fade-in" />
        </router-view>
      </el-main>
    </el-container>

    <!--
      还在用初始密码时必须先改。
      放在 Layout 而不是登录页：登录后才有令牌能调改密接口，
      而且用 :close-on-click-modal="false" + 隐藏关闭按钮，让人绕不过去。
    -->
    <el-dialog
      v-model="forcePwd"
      title="请先改掉初始密码"
      width="440px"
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      :show-close="false"
    >
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="你正在使用管理员给的初始密码"
        description="这个密码管理员知道。改掉之后才能继续使用。"
        style="margin-bottom: 14px"
      />
      <el-form label-width="80px">
        <el-form-item label="原密码">
          <el-input v-model="pwdForm.oldPwd" type="password" show-password />
        </el-form-item>
        <el-form-item label="新密码">
          <el-input v-model="pwdForm.newPwd" type="password" show-password placeholder="至少 6 位，不能全是数字" />
        </el-form-item>
        <el-form-item label="再输一次">
          <el-input v-model="pwdForm.confirm" type="password" show-password />
        </el-form-item>
      </el-form>
      <el-alert v-if="pwdError" :title="pwdError" type="error" :closable="false" show-icon />
      <template #footer>
        <el-button text @click="logout">先退出</el-button>
        <el-button type="primary" :loading="pwdLoading" @click="submitPwd">改好继续</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElNotification } from 'element-plus'
import {
  DataBoard, Cpu, SetUp, Setting, Tickets, Folder, VideoPlay, ChatDotRound,
  ChatLineRound, Stamp, Collection, TrendCharts, Document, UserFilled, Avatar,
  Coin, Fold, Expand
} from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { changeOwnPassword } from '@/api/user'
import { pendingApprovalCount } from '@/api/approval'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const collapsed = ref(false)
const asideWidth = computed(() => (collapsed.value ? 'var(--sidebar-collapsed)' : 'var(--sidebar-width)'))

/**
 * 导航条目。
 *
 * `perm` 只在少数条目上出现（目前只有「用户与角色」），
 * `labelOf: 'ai'` 表示这个标签要替换成"我那个 AI 总管的名字"（见 menuLabel）。
 * 显式声明类型，否则 TS 从字面量数组推断出的联合类型里没有这两个可选字段，
 * 在 visibleGroups 与模板里访问就直接报 TS2339。
 */
interface NavItem {
  path: string
  label: string
  icon: unknown
  perm?: string
  labelOf?: 'ai'
}

interface NavGroup {
  title: string
  items: NavItem[]
}

/**
 * 导航分组。
 *
 * <p>分成六组对应六种使用场景：看总体、指挥、干活、管理、追溯、设置。
 * 「执行台」从原来的平级条目挪到「Agent」组里 —— 它是 Agent 的运行视图，
 * 不是独立功能；「能力配置」同理。
 */
const GROUPS: NavGroup[] = [
  {
    title: '总览',
    items: [
      { path: '/dashboard', label: '系统首页', icon: DataBoard }
    ]
  },
  {
    title: '指挥',
    items: [
      // labelOf: 'ai' 的菜单项，标签会替换成"我那个 AI 总管的名字"。
      // 写死「跟小明说话」的话，给自己助手改过名的人点进来还是看到"小明"，
      // 会以为改名没生效 —— 而这类"看着没生效"的错觉最难排查。
      { path: '/chat', label: '跟你的 AI 说话', labelOf: 'ai', icon: ChatDotRound },
      { path: '/identity', label: 'AI 身份', icon: Avatar },
      { path: '/wechat', label: '微信连接', icon: ChatLineRound }
    ]
  },
  {
    title: '干活',
    items: [
      { path: '/tasks', label: '任务管理', icon: Tickets },
      { path: '/projects', label: '项目管理', icon: Folder }
    ]
  },
  {
    title: 'Agent',
    items: [
      { path: '/agents', label: 'Agent 管理', icon: Cpu },
      { path: '/agents/console', label: '执行台', icon: VideoPlay },
      { path: '/agents/capabilities', label: '能力配置', icon: SetUp }
    ]
  },
  {
    title: '追溯',
    items: [
      { path: '/approvals', label: '审批中心', icon: Stamp },
      { path: '/memories', label: '记忆管理', icon: Collection },
      { path: '/monitor', label: '运行监控', icon: TrendCharts },
      { path: '/usage', label: 'Token 用量', icon: Coin },
      { path: '/audit', label: '操作日志', icon: Document }
    ]
  },
  {
    title: '设置',
    items: [
      { path: '/dispatch-rules', label: '调度规则', icon: SetUp },
      { path: '/system-config', label: '系统配置', icon: Setting },
      { path: '/users', label: '用户与角色', icon: UserFilled, perm: 'user:view' }
    ]
  }
]

const visibleGroups = computed(() =>
  GROUPS.map((g) => ({ ...g, items: g.items.filter((i) => !i.perm || auth.can(i.perm)) }))
    .filter((g) => g.items.length)
)

/**
 * 菜单文案。
 *
 * ⚠ 目前是"命令里带名字"这一种模式：名字来自 /users/me 的 aiName，
 * 没拉到就退回不带名字的版本（「跟你的 AI 说话」）。
 *
 * 不在这里判断"名字是不是小明"：那是数据，不是代码。
 */
function menuLabel(item: NavItem): string {
  if (item.labelOf === 'ai' && auth.aiName) {
    return `跟${auth.aiName}说话`
  }
  return item.label
}

const pageTitle = computed(() => {
  // 对话页的标题也要跟着名字走：顶栏写「跟小明说话」而左边菜单写「跟小北说话」，
  // 同一个人会以为点错了页面。
  if (route.path === '/chat' && auth.aiName) {
    return `跟${auth.aiName}说话`
  }
  return (route.meta.title as string) || 'AI 研发中枢'
})
const pageDesc = computed(() => (route.meta.desc as string) || '')

/** 顶栏健康指示：只看后端是否可达，不阻塞页面。 */
const healthTone = ref<'ok' | 'bad' | 'idle'>('idle')
const healthLabel = computed(() =>
  healthTone.value === 'ok' ? '服务正常' : healthTone.value === 'bad' ? '服务异常' : ''
)
const healthText = ref('')

async function checkHealth() {
  try {
    const res = await fetch('/api/health', { signal: AbortSignal.timeout(4000) })
    const body = await res.json()
    const db = body?.data?.database === 'UP'
    healthTone.value = db ? 'ok' : 'bad'
    healthText.value = db ? 'Hub 与数据库均正常' : 'Hub 可达，但数据库不通'
  } catch {
    healthTone.value = 'bad'
    healthText.value = '连不上 Hub 后端'
  }
}

const ROLE_NAMES: Record<string, string> = { ADMIN: '管理员', OPERATOR: '操作员', VIEWER: '只读' }
const roleText = computed(() => auth.roleCodes.map((c) => ROLE_NAMES[c] || c).join(' / '))

// ---------------------------------------------------------------- 强制改密
const forcePwd = ref(false)
const pwdLoading = ref(false)
const pwdError = ref('')
const pwdForm = reactive({ oldPwd: '', newPwd: '', confirm: '' })

// 权限清单可能在 Layout 挂载之后才拉回来，所以用 watch 而不是 onMounted。
watch(
  () => auth.mustChangePassword,
  (v) => {
    if (v) forcePwd.value = true
  },
  { immediate: true }
)

async function submitPwd() {
  pwdError.value = ''
  if (pwdForm.newPwd !== pwdForm.confirm) {
    pwdError.value = '两次输入的新密码不一样'
    return
  }
  pwdLoading.value = true
  try {
    await changeOwnPassword(pwdForm.oldPwd, pwdForm.newPwd)
    auth.mustChangePassword = false
    forcePwd.value = false
    pwdForm.oldPwd = pwdForm.newPwd = pwdForm.confirm = ''
    ElMessage.success('密码已更新')
  } catch (e) {
    pwdError.value = (e as Error).message
  } finally {
    pwdLoading.value = false
  }
}

function logout() {
  auth.logout()
  router.push('/login')
}

// 每 60 秒刷一次健康状态。间隔不能太短：这个接口会真的打数据库。
checkHealth()
const timer = setInterval(checkHealth, 60000)

/**
 * 待审批数。
 *
 * 30 秒一次，比健康检查快一档：一个 Agent 卡在等审批上时，
 * 那个任务其实已经停住了，人越早知道越好；而健康状态几十秒的变化无所谓。
 *
 * 只在数字变大时弹通知。要是每次轮询都弹，人在页面里待久了会被反复打断
 * —— 通知的作用是"让你第一次注意到"，不是"持续提醒"。
 * 也不在 /approvals 页弹：他正在看那个列表。
 */
const pendingCount = ref(0)

async function pollApprovals() {
  try {
    const n = await pendingApprovalCount()
    const prev = pendingCount.value
    pendingCount.value = n
    if (n > prev && route.path !== '/approvals') {
      ElNotification({
        title: '有新的审批等着你',
        message: `现在有 ${n} 个操作在等你点头。Agent 会停在那里，你不批它不会往下走。`,
        type: 'warning',
        duration: 8000,
        onClick: () => router.push('/approvals')
      })
    }
  } catch {
    // 拉不到就保持上一次的值。这个数字是提示用的，
    // 因为它失败而弹个错，只会让人以为系统坏了。
  }
}

pollApprovals()
const approvalTimer = setInterval(pollApprovals, 30000)

onUnmounted(() => {
  clearInterval(timer)
  clearInterval(approvalTimer)
})
</script>

<style scoped>
.layout {
  height: 100%;
}

/* ------------------------------------------------------------------ 侧栏 */
.aside {
  background: var(--bg-surface);
  border-right: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  transition: width 0.18s ease;
  overflow: hidden;
}

.brand {
  height: var(--header-height);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  border-bottom: 1px solid var(--border);
  cursor: pointer;
  flex: none;
}
.brand__mark {
  width: 28px;
  height: 28px;
  flex: none;
  border-radius: 8px;
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
  color: var(--bg-surface);
  font-size: 15px;
  font-weight: 700;
  display: grid;
  place-items: center;
  box-shadow: 0 2px 6px rgba(61, 106, 245, 0.28);
}
.brand__text {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
  overflow: hidden;
  white-space: nowrap;
}
.brand__text b {
  font-size: var(--text-base);
  font-weight: 650;
  color: var(--ink-900);
  letter-spacing: -0.01em;
}
.brand__text i {
  font-size: 10px;
  font-style: normal;
  color: var(--ink-400);
  letter-spacing: 0.04em;
  text-transform: uppercase;
}

.nav-scroll {
  flex: 1;
  min-height: 0;
}

.nav {
  border-right: none;
  padding: var(--space-2) var(--space-2) var(--space-4);
  --el-menu-bg-color: transparent;
  --el-menu-hover-bg-color: var(--bg-hover);
  --el-menu-text-color: var(--ink-600);
  --el-menu-active-color: var(--brand-600);
  --el-menu-item-height: 38px;
}

.nav__group {
  padding: var(--space-3) var(--space-3) var(--space-1);
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-400);
  letter-spacing: 0.06em;
}
.nav__group:first-child {
  padding-top: var(--space-1);
}
.nav__divider {
  height: 1px;
  margin: var(--space-2) var(--space-2);
  background: var(--border);
}

.nav :deep(.el-menu-item) {
  border-radius: var(--radius-sm);
  margin-bottom: 1px;
  font-size: var(--text-sm);
}
.nav :deep(.el-menu-item.is-active) {
  background: var(--brand-50);
  font-weight: 600;
}

/*
 * 待审批徽标。
 * el-menu-item 的 title 槽是 flex 布局，徽标用 margin-left:auto 顶到最右，
 * 这样即使菜单名很长也不会把它挤掉。
 */
.nav__label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.nav__badge {
  margin-left: auto;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--danger-500, #e5484d);
  color: #fff;
  font-size: 11px;
  font-weight: 600;
  line-height: 18px;
  text-align: center;
  flex: none;
}
.nav :deep(.el-menu-item.is-active)::before {
  /* 左侧 3px 竖条：比只换颜色更容易一眼定位 */
  content: '';
  position: absolute;
  left: 0;
  top: 9px;
  bottom: 9px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--brand-500);
}
.nav :deep(.el-menu-item .el-icon) {
  font-size: 16px;
  color: var(--ink-400);
}
.nav :deep(.el-menu-item.is-active .el-icon) {
  color: var(--brand-600);
}

.aside__foot {
  flex: none;
  border-top: 1px solid var(--border);
  padding: var(--space-2);
  display: flex;
  justify-content: flex-end;
}
.is-collapsed .aside__foot {
  justify-content: center;
}
.collapse-btn {
  border: none;
  background: transparent;
  color: var(--ink-400);
  width: 28px;
  height: 28px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  display: grid;
  place-items: center;
}
.collapse-btn:hover {
  background: var(--bg-hover);
  color: var(--ink-700);
}

/* ------------------------------------------------------------------ 顶栏 */
.main-wrap {
  min-width: 0;
}

.header {
  height: var(--header-height);
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: 0 var(--space-5);
  flex: none;
}
.header__left {
  display: flex;
  align-items: baseline;
  gap: 10px;
  min-width: 0;
}
.header__title {
  font-size: var(--text-md);
  font-weight: 650;
  color: var(--ink-900);
  letter-spacing: -0.01em;
  white-space: nowrap;
}
.header__desc {
  font-size: var(--text-xs);
  color: var(--ink-400);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.header__right {
  display: flex;
  align-items: center;
  gap: 10px;
}
.header__logout {
  color: var(--ink-500);
  font-size: var(--text-sm);
}

.health {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-xs);
  color: var(--ink-500);
  padding: 3px 9px;
  border-radius: var(--radius-full);
  background: var(--bg-subtle);
}
.health__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--ink-400);
}
.health--ok .health__dot {
  background: var(--success);
  box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.12);
}
.health--ok {
  color: var(--success-dark);
  background: var(--success-bg);
}
.health--bad .health__dot {
  background: var(--danger);
  box-shadow: 0 0 0 3px rgba(220, 38, 38, 0.12);
}
.health--bad {
  color: var(--danger-dark);
  background: var(--danger-bg);
}

.user {
  display: flex;
  align-items: center;
  gap: 7px;
}
.user__avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--brand-50);
  color: var(--brand-600);
  font-size: var(--text-xs);
  font-weight: 700;
  display: grid;
  place-items: center;
}
.user__name {
  font-size: var(--text-sm);
  color: var(--ink-700);
}

/* ------------------------------------------------------------------ 内容区 */
.main {
  background: var(--bg-app);
  padding: var(--space-5);
  overflow-y: auto;
}
</style>
