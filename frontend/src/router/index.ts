import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const routes: RouteRecordRaw[] = [
  { path: '/login', name: 'login', component: () => import('@/views/Login.vue') },
  {
    path: '/',
    name: 'layout',
    component: () => import('@/views/Layout.vue'),
    redirect: '/dashboard',
    children: [
      { path: 'dashboard', name: 'dashboard', component: () => import('@/views/Dashboard.vue'), meta: { title: '系统首页' } },
      { path: 'chat', name: 'chat', component: () => import('@/views/identity/Chat.vue'), meta: { title: '跟小明说话' } },
      { path: 'identity', name: 'identity', component: () => import('@/views/identity/Identity.vue'), meta: { title: 'AI 身份' } },
      { path: 'agents', name: 'agents', component: () => import('@/views/agent/AgentList.vue'), meta: { title: 'Agent 管理' } },
      { path: 'agents/console', name: 'agent-console', component: () => import('@/views/agent/AgentConsole.vue'), meta: { title: '执行台' } },
      { path: 'agents/capabilities', name: 'agent-capabilities', component: () => import('@/views/agent/AgentCapability.vue'), meta: { title: 'Agent 能力配置' } },
      { path: 'agents/:id', name: 'agent-detail', component: () => import('@/views/agent/AgentDetail.vue'), meta: { title: 'Agent 详情' } },
      { path: 'tasks', name: 'tasks', component: () => import('@/views/task/TaskList.vue'), meta: { title: '任务管理' } },
      { path: 'tasks/:taskNo', name: 'task-detail', component: () => import('@/views/task/TaskDetail.vue'), meta: { title: '任务详情' } },
      { path: 'projects', name: 'projects', component: () => import('@/views/project/ProjectList.vue'), meta: { title: '项目管理' } },
      { path: 'wechat', name: 'wechat', component: () => import('@/views/channel/WeChat.vue'), meta: { title: '微信连接' } },
      { path: 'approvals', name: 'approvals', component: () => import('@/views/approval/ApprovalList.vue'), meta: { title: '审批中心' } },
      { path: 'memories', name: 'memories', component: () => import('@/views/memory/MemoryList.vue'), meta: { title: '记忆管理' } },
      { path: 'monitor', name: 'monitor', component: () => import('@/views/monitor/Monitor.vue'), meta: { title: '运行监控' } },
      { path: 'usage', name: 'usage', component: () => import('@/views/monitor/Usage.vue'), meta: { title: 'Token 用量' } },
      { path: 'audit', name: 'audit', component: () => import('@/views/system/AuditLog.vue'), meta: { title: '操作日志' } },
      { path: 'dispatch-rules', name: 'dispatch-rules', component: () => import('@/views/system/DispatchRule.vue'), meta: { title: '调度规则' } },
      { path: 'system-config', name: 'system-config', component: () => import('@/views/system/SystemConfig.vue'), meta: { title: '系统配置' } },
      { path: 'users', name: 'users', component: () => import('@/views/system/UserList.vue'), meta: { title: '用户与角色' } }
    ]
  }
]

const router = createRouter({ history: createWebHistory(), routes })

router.beforeEach(async (to) => {
  const auth = useAuthStore()
  if (to.path !== '/login' && !auth.token) return { path: '/login' }
  if (to.path === '/login' && auth.token) return { path: '/dashboard' }
  // 有令牌但还没拿到权限清单时先拉一次。失败不影响跳转（后端仍会拦），
  // 只是页面上的按钮会按"无权限"灰掉，这就够了。
  if (auth.token && !auth.meLoaded) await auth.loadMe()
  return true
})

export default router
