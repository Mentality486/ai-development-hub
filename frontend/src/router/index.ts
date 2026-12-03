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
      { path: 'dashboard', name: 'dashboard', component: () => import('@/views/Dashboard.vue'), meta: { title: '系统首页', desc: 'Agent、任务、微信连接的实时概况' } },
      // 这里的 title 只是兜底：Layout 会用当前账号那个 AI 的真实名字覆盖它
      // （见 Layout.vue 的 pageTitle）。写死一个人的名字，别人看到会以为改名没生效。
      { path: 'chat', name: 'chat', component: () => import('@/views/identity/Chat.vue'), meta: { title: '跟你的 AI 说话', desc: '直接和你的中枢 AI 对话' } },
      { path: 'identity', name: 'identity', component: () => import('@/views/identity/Identity.vue'), meta: { title: 'AI 身份', desc: '人格、职责、规则与所用模型' } },
      { path: 'agents', name: 'agents', component: () => import('@/views/agent/AgentList.vue'), meta: { title: 'Agent 管理', desc: '已安装的执行体与它们的可用状态' } },
      { path: 'agents/console', name: 'agent-console', component: () => import('@/views/agent/AgentConsole.vue'), meta: { title: '执行台', desc: '让指定 Agent 立刻跑一段命令' } },
      { path: 'agents/capabilities', name: 'agent-capabilities', component: () => import('@/views/agent/AgentCapability.vue'), meta: { title: 'Agent 能力配置', desc: '语言、框架、擅长领域的打分依据' } },
      { path: 'agents/:id', name: 'agent-detail', component: () => import('@/views/agent/AgentDetail.vue'), meta: { title: 'Agent 详情', desc: '探测结果、历史执行与配置' } },
      { path: 'tasks', name: 'tasks', component: () => import('@/views/task/TaskList.vue'), meta: { title: '任务管理', desc: '所有派给 Agent 的任务与它们的验收结果' } },
      { path: 'tasks/:taskNo', name: 'task-detail', component: () => import('@/views/task/TaskDetail.vue'), meta: { title: '任务详情', desc: '执行过程、改动文件与验收证据' } },
      { path: 'projects', name: 'projects', component: () => import('@/views/project/ProjectList.vue'), meta: { title: '项目管理', desc: '纳管仓库、负责人与构建命令' } },
      { path: 'wechat', name: 'wechat', component: () => import('@/views/channel/WeChat.vue'), meta: { title: '微信连接', desc: '扫码登录、白名单与消息记录' } },
      { path: 'approvals', name: 'approvals', component: () => import('@/views/approval/ApprovalList.vue'), meta: { title: '审批中心', desc: '需要你点头的高危动作' } },
      { path: 'memories', name: 'memories', component: () => import('@/views/memory/MemoryList.vue'), meta: { title: '记忆管理', desc: '你的 AI 记得的事，以及它从哪来' } },
      { path: 'monitor', name: 'monitor', component: () => import('@/views/monitor/Monitor.vue'), meta: { title: '运行监控', desc: '服务健康、队列积压与资源占用' } },
      { path: 'usage', name: 'usage', component: () => import('@/views/monitor/Usage.vue'), meta: { title: 'Token 用量', desc: '按模型与时间统计的消耗' } },
      { path: 'audit', name: 'audit', component: () => import('@/views/system/AuditLog.vue'), meta: { title: '操作日志', desc: '谁在什么时候做了什么' } },
      { path: 'dispatch-rules', name: 'dispatch-rules', component: () => import('@/views/system/DispatchRule.vue'), meta: { title: '调度规则', desc: '派活时如何给 Agent 打分' } },
      { path: 'system-config', name: 'system-config', component: () => import('@/views/system/SystemConfig.vue'), meta: { title: '系统配置', desc: '令牌生命周期、保留策略等运行参数' } },
      { path: 'users', name: 'users', component: () => import('@/views/system/UserList.vue'), meta: { title: '用户与角色', desc: '成员、角色与团队长' } }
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
