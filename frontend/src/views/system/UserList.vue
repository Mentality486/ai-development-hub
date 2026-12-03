<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search, MoreFilled } from '@element-plus/icons-vue'
import {
  listUsers, listRoles, listPermissions, createUser, updateUser,
  setUserStatus, resetUserPassword, deleteUser, setUserTeamLead,
  createRole, updateRole, deleteRole,
  type HubUser, type HubRole, type HubPermission
} from '@/api/user'
import { listWhitelist, bindWhitelistUser, listChannels, type ChannelUser } from '@/api/channel'
import { useAuthStore } from '@/stores/auth'
import { fmtAgo, fmtTimeSec } from '@/utils/time'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

// tab 同步到地址栏，刷新或分享链接时不会跳回「用户」。
const tab = ref<'users' | 'roles'>(route.query.tab === 'roles' ? 'roles' : 'users')
watch(tab, (v) => {
  router.replace({ query: { ...route.query, tab: v === 'roles' ? 'roles' : undefined } })
})
const loading = ref(false)
const users = ref<HubUser[]>([])
const roles = ref<HubRole[]>([])
const permissions = ref<HubPermission[]>([])

const keyword = ref('')
const statusFilter = ref<'' | 'ACTIVE' | 'DISABLED'>('')

const filteredUsers = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return users.value.filter((u) => {
    if (statusFilter.value && u.status !== statusFilter.value) return false
    if (!kw) return true
    return [u.username, u.displayName, u.phone, u.remark]
      .filter(Boolean)
      .some((v) => String(v).toLowerCase().includes(kw))
  })
})

/** 权限点按 code 前缀分组，编辑角色时看着不像一锅粥。 */
const permissionGroups = computed(() => {
  const map = new Map<string, HubPermission[]>()
  for (const p of permissions.value) {
    const group = p.code.split(':')[0] || 'other'
    if (!map.has(group)) map.set(group, [])
    map.get(group)!.push(p)
  }
  return [...map.entries()]
    .sort((a, b) => (a[1][0]?.sort ?? 0) - (b[1][0]?.sort ?? 0))
    .map(([group, items]) => ({ group, items }))
})

const GROUP_LABELS: Record<string, string> = {
  dashboard: '首页', agent: 'Agent', task: '任务', project: '项目',
  channel: '微信连接', approval: '审批', memory: '记忆', monitor: '监控',
  audit: '操作日志', setting: '调度规则', identity: 'AI 身份', user: '用户'
}
const groupLabel = (g: string) => GROUP_LABELS[g] || g

/** 头像里的那个字：优先姓名首字，没有就用登录名首字母。 */
function initial(u: HubUser) {
  const s = (u.displayName || u.username || '?').trim()
  return s.slice(0, 1).toUpperCase()
}

/** 头像配色按 id 取模，纯为了让人在列表里靠颜色认人，没有语义。 */
const AVATAR_TONES = ['a', 'b', 'c', 'd', 'e']
function tone(u: HubUser) {
  return AVATAR_TONES[Math.abs(u.id) % AVATAR_TONES.length]
}

// ------------------------------------------------------------------ 加载

async function reload() {
  loading.value = true
  try {
    const [u, r, p] = await Promise.all([listUsers(), listRoles(), listPermissions()])
    users.value = u
    roles.value = r
    permissions.value = p
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void reload()
  void loadWhitelist()
})

// ------------------------------------------------------------------ 微信绑定
//
// 一个系统账号 ↔ 一个微信。两边的数据在两张表上：
//   hub_channel_user.user_id  —— 谁的微信（消息进来时按它找 AI 总管）
//   hub_channel.owner_user_id —— 谁的机器人（默认给谁用）
// 这里只管前者：白名单成员绑到账号上，之后他说话走他自己的小明。
//
// 为什么放在「用户与角色」页而不是微信页：
// 这件事的提问方式是"给张三绑哪个微信"，主语是人不是号。
// 微信页那边是"这个号归谁"，主语是号，两处都要有入口，各自顺着自己的主语走。

const whitelist = ref<(ChannelUser & { channelName?: string })[]>([])
const channelNames = ref(new Map<string, string>())
const bindDlg = ref(false)
const bindTarget = ref<HubUser | null>(null)
const bindChoice = ref<number | null>(null)
const binding = ref(false)

/** userId → 白名单成员，反查某人绑了哪个微信。 */
const boundByUser = computed(() => {
  const m = new Map<number, ChannelUser>()
  for (const w of whitelist.value) {
    if (w.userId != null) m.set(w.userId, w)
  }
  return m
})

/**
 * 选项上要带渠道名。
 *
 * 原因是实测撞见的：两个微信号都能叫「王冲（本人）」（一个是 WeClaw 时代的旧标识，
 * 一个是自研通道扫码拿到的真实标识），下拉里并排两条一模一样的文字，
 * 选错了就是把汇报发到另一个微信号去。
 */
function whitelistLabel(w: ChannelUser & { channelName?: string }) {
  return w.displayName || w.externalUserId
}
function whitelistHint(w: ChannelUser & { channelKey?: string }) {
  const ch = channelNames.value.get(w.channelKey ?? '') || w.channelKey || ''
  return ch ? `${ch} · ${w.externalUserId}` : w.externalUserId
}

async function loadWhitelist() {
  try {
    // 把每个渠道的白名单都拉一遍：一个人可能在不同微信号里各有一条记录。
    const channels = await listChannels()
    channelNames.value = new Map(channels.map((c) => [c.channelKey, c.displayName || c.channelKey]))
    const lists = await Promise.all(
      channels.map((c) =>
        listWhitelist(c.channelKey)
          .then((rows) => rows.map((r) => ({ ...r, channelKey: c.channelKey })))
          .catch(() => [] as ChannelUser[])
      )
    )
    whitelist.value = lists.flat()
  } catch {
    // 白名单拿不到不该让整页报错 —— 它是附加信息
    whitelist.value = []
  }
}

function openBind(u: HubUser) {
  bindTarget.value = u
  bindChoice.value = boundByUser.value.get(u.id)?.id ?? null
  bindDlg.value = true
}

async function submitBind() {
  if (!bindTarget.value) return
  binding.value = true
  try {
    const userId = bindTarget.value.id
    // 先解绑这个账号原有的（后端有唯一索引，不解会撞）
    const exists = boundByUser.value.get(userId)
    if (exists && exists.id !== bindChoice.value) {
      await bindWhitelistUser(exists.id, null)
    }
    if (bindChoice.value != null) {
      await bindWhitelistUser(bindChoice.value, userId)
      ElMessage.success('已绑定')
    } else {
      ElMessage.success('已解绑')
    }
    bindDlg.value = false
    await loadWhitelist()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    binding.value = false
  }
}

// ------------------------------------------------------------------ 用户表单

const userDialog = ref(false)
const editing = ref<HubUser | null>(null)
const form = ref({
  username: '',
  password: '',
  displayName: '',
  phone: '',
  remark: '',
  roleCodes: [] as string[],
  /** AI 总管的名字。只在建号时用；编辑态走「AI 身份」页的改名入口。 */
  aiName: ''
})

function openCreate() {
  editing.value = null
  form.value = {
    username: '', password: '', displayName: '', phone: '', remark: '',
    roleCodes: [], aiName: ''
  }
  userDialog.value = true
}

function openEdit(u: HubUser) {
  editing.value = u
  form.value = {
    username: u.username,
    password: '',
    displayName: u.displayName || '',
    phone: u.phone || '',
    remark: u.remark || '',
    roleCodes: [...u.roleCodes],
    aiName: ''
  }
  userDialog.value = true
}

async function submitUser() {
  if (!form.value.roleCodes.length) {
    ElMessage.warning('至少要选一个角色')
    return
  }
  try {
    if (editing.value) {
      await updateUser(editing.value.id, {
        displayName: form.value.displayName,
        phone: form.value.phone,
        remark: form.value.remark,
        roleCodes: form.value.roleCodes
      })
      ElMessage.success('已保存')
    } else {
      const r = await createUser({
        username: form.value.username,
        password: form.value.password,
        displayName: form.value.displayName || undefined,
        phone: form.value.phone || undefined,
        remark: form.value.remark || undefined,
        roleCodes: form.value.roleCodes,
        aiName: form.value.aiName || undefined
      })
      // 名字有没有真正建成要看后端回的 aiName：建 AI 身份失败时账号仍在，
      // 这时说"用户已创建"是对的，但不能顺口带上一个并不存在的名字
      ElMessage.success(
        r.aiName
          ? `用户已创建，他的 AI 总管叫「${r.aiName}」。请把初始密码告诉对方 —— 首次登录会要求改密`
          : '用户已创建，请把初始密码告诉对方 —— 他登录后会被要求改密'
      )
    }
    userDialog.value = false
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/**
 * 「更多」下拉的分发。
 *
 * <p>把四个低频动作（团队长、停用、重置密码、删除）收进下拉，是因为六个
 * 按钮平铺会把表格挤到读不了 —— 但收进去之后它们各自仍是独立动作，
 * 仍然各自弹确认框，没有合并成一次「批量操作」。
 */
async function onMoreAction(cmd: string, u: HubUser) {
  if (cmd === 'teamLead') return toggleTeamLead(u)
  if (cmd === 'status') return toggleStatus(u)
  if (cmd === 'reset') return doReset(u)
  if (cmd === 'delete') return doDelete(u)
}

async function toggleStatus(u: HubUser) {
  const next = u.status !== 'ACTIVE'
  try {
    await setUserStatus(u.id, next)
    ElMessage.success(next ? '已启用' : '已停用')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/**
 * 设为 / 取消团队长。
 *
 * 特意加一步确认：这个操作改的是可见范围，不是资料。取消之后那个人
 * 立刻只能看到自己，页面上不会有任何"刚才发生了什么"的痕迹。
 */
async function toggleTeamLead(u: HubUser) {
  const next = !u.teamLead
  try {
    await ElMessageBox.confirm(
      next
        ? `把「${u.username}」设为团队长？他之后能看到团队全部成员与全部项目。`
        : `取消「${u.username}」的团队长身份？取消后他只能看到自己，以及归他负责的项目。`,
      next ? '设为团队长' : '取消团队长',
      { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await setUserTeamLead(u.id, next)
    ElMessage.success(next ? '已设为团队长' : '已取消团队长')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function doReset(u: HubUser) {
  try {
    await ElMessageBox.confirm(
      `会生成一个新的临时密码，原密码立即失效。确定重置「${u.username}」的密码吗？`,
      '重置密码', { type: 'warning', confirmButtonText: '重置', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    const res = await resetUserPassword(u.id)
    await ElMessageBox.alert(
      `临时密码：${res.tempPassword}\n\n只显示这一次，请立刻记下来。对方登录后会被要求改密。`,
      `「${res.username}」的密码已重置`,
      { confirmButtonText: '我已记下', dangerouslyUseHTMLString: false })
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function doDelete(u: HubUser) {
  try {
    await ElMessageBox.confirm(
      `确定删除用户「${u.username}」吗？这个操作不可撤销。`,
      '删除用户', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await deleteUser(u.id)
    ElMessage.success('已删除')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ------------------------------------------------------------------ 角色表单

const roleDialog = ref(false)
const editingRole = ref<HubRole | null>(null)
const roleForm = ref({ code: '', name: '', description: '', permissions: [] as string[] })

function openCreateRole() {
  editingRole.value = null
  roleForm.value = { code: '', name: '', description: '', permissions: [] }
  roleDialog.value = true
}

function openEditRole(r: HubRole) {
  editingRole.value = r
  roleForm.value = {
    code: r.code,
    name: r.name,
    description: r.description || '',
    permissions: [...r.permissions]
  }
  roleDialog.value = true
}

async function submitRole() {
  try {
    if (editingRole.value) {
      await updateRole(editingRole.value.id, {
        name: roleForm.value.name,
        description: roleForm.value.description,
        permissions: roleForm.value.permissions
      })
      ElMessage.success('已保存')
    } else {
      await createRole({
        code: roleForm.value.code,
        name: roleForm.value.name,
        description: roleForm.value.description,
        permissions: roleForm.value.permissions
      })
      ElMessage.success('角色已创建')
    }
    roleDialog.value = false
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function doDeleteRole(r: HubRole) {
  try {
    await ElMessageBox.confirm(
      `确定删除角色「${r.name}」吗？它勾选的权限配置会一起消失。`,
      '删除角色', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await deleteRole(r.id)
    ElMessage.success('已删除')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

const roleLabel = (code: string) => roles.value.find((r) => r.code === code)?.name || code
const canManage = computed(() => auth.isAdmin || auth.permissions.includes('user:manage'))

const activeCount = computed(() => users.value.filter((u) => u.status === 'ACTIVE').length)
const leadCount = computed(() => users.value.filter((u) => u.teamLead).length)
const boundCount = computed(() => users.value.filter((u) => boundByUser.value.get(u.id)).length)
</script>

<template>
  <div class="page">
    <!-- 页面级切换用 chip，不用 radio-group：和审批/记忆两页保持同一套语言 -->
    <div class="toolbar">
      <div class="chips">
        <button class="chip" :class="{ 'is-active': tab === 'users' }" @click="tab = 'users'">
          用户 <b class="n">{{ users.length }}</b>
        </button>
        <button class="chip" :class="{ 'is-active': tab === 'roles' }" @click="tab = 'roles'">
          角色与权限 <b class="n">{{ roles.length }}</b>
        </button>
      </div>
      <div class="toolbar__right">
        <template v-if="tab === 'users'">
          <el-input
            v-model="keyword"
            placeholder="搜登录名 / 姓名 / 手机 / 备注"
            clearable
            size="small"
            class="toolbar__search"
          >
            <template #prefix><el-icon><Search /></el-icon></template>
          </el-input>
          <el-select v-model="statusFilter" placeholder="全部状态" clearable size="small" style="width: 118px">
            <el-option label="启用中" value="ACTIVE" />
            <el-option label="已停用" value="DISABLED" />
          </el-select>
        </template>
        <el-button
          type="primary"
          size="small"
          :icon="Plus"
          :disabled="!canManage"
          @click="tab === 'users' ? openCreate() : openCreateRole()"
        >
          {{ tab === 'users' ? '新增用户' : '新增角色' }}
        </el-button>
      </div>
    </div>

    <!-- 只读权限的提示压成一行，不用 el-alert 占掉 60px -->
    <div v-if="!canManage" class="notice">
      你只有查看权限。修改用户与角色需要「用户管理」权限，找管理员加。
    </div>

    <template v-if="tab === 'users'">
      <div class="summary">
        <span><b>{{ users.length }}</b> 个账号</span>
        <span class="dot">·</span>
        <span><b>{{ activeCount }}</b> 启用中</span>
        <span class="dot">·</span>
        <span><b>{{ leadCount }}</b> 团队长</span>
        <span class="dot">·</span>
        <span><b>{{ boundCount }}</b> 已绑微信</span>
      </div>

      <el-table v-loading="loading" :data="filteredUsers" size="small">
        <el-table-column label="账号" min-width="190">
          <template #default="{ row }">
            <div class="who">
              <span class="avatar" :class="'avatar--' + tone(row)">{{ initial(row) }}</span>
              <div class="who__text">
                <div class="who__name">
                  {{ row.displayName || row.username }}
                  <span v-if="row.id === auth.userId" class="mini mini--me">我</span>
                  <span v-if="row.teamLead" class="mini mini--lead">团队长</span>
                </div>
                <div class="who__sub">{{ row.username }}</div>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="角色" min-width="150">
          <template #default="{ row }">
            <span v-for="c in row.roleCodes" :key="c" class="role" :class="c === 'ADMIN' ? 'role--admin' : ''">
              {{ roleLabel(c) }}
            </span>
            <span v-if="!row.roleCodes.length" class="dash">无角色</span>
          </template>
        </el-table-column>
        <el-table-column label="手机" width="126">
          <template #default="{ row }">
            <span v-if="row.phone" class="num">{{ row.phone }}</span>
            <span v-else class="dash">—</span>
          </template>
        </el-table-column>
        <el-table-column label="绑定微信" min-width="152">
          <template #default="{ row }">
            <span v-if="boundByUser.get(row.id)" class="wx">
              <span class="wx__dot" />
              {{ boundByUser.get(row.id)!.displayName || boundByUser.get(row.id)!.externalUserId }}
            </span>
            <span v-else class="dash">未绑定</span>
          </template>
        </el-table-column>
        <el-table-column label="备注" min-width="120" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.remark">{{ row.remark }}</span>
            <span v-else class="dash">—</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="128">
          <template #default="{ row }">
            <span class="state" :class="row.status === 'ACTIVE' ? 'state--on' : 'state--off'">
              <span class="state__dot" />{{ row.status === 'ACTIVE' ? '启用中' : '已停用' }}
            </span>
            <span v-if="row.mustChangePassword" class="mini mini--warn">待改密</span>
          </template>
        </el-table-column>
        <el-table-column label="最近登录" width="150">
          <template #default="{ row }">
            <!-- 之前直接渲染 lastLoginAt，用户看到的是 2026-12-03T14:56:37.127 这种原文 -->
            <el-tooltip v-if="row.lastLoginAt" :content="fmtTimeSec(row.lastLoginAt)" placement="top">
              <span class="num">{{ fmtAgo(row.lastLoginAt) }}</span>
            </el-tooltip>
            <span v-else class="dash">从未登录</span>
          </template>
        </el-table-column>
        <!--
          操作列：高频的两个（编辑、绑定微信）留在外面，其余收进「更多」。
          六个按钮平铺要 390px，表格本身才 1500px 出头，结果把「状态」列
          挤得只剩半个「启」字 —— 列宽在这里不是排版偏好，是能不能读的问题。
        -->
        <el-table-column label="操作" width="196" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" :disabled="!canManage" @click="openEdit(row)">
              编辑
            </el-button>
            <el-button link type="primary" size="small" :disabled="!canManage" @click="openBind(row)">
              绑定微信
            </el-button>
            <el-dropdown trigger="click" @command="(c: string) => onMoreAction(c, row)">
              <el-button link size="small" :disabled="!canManage" class="more">
                <el-icon><MoreFilled /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="teamLead" :disabled="row.id === auth.userId">
                    {{ row.teamLead ? '取消团队长' : '设为团队长' }}
                  </el-dropdown-item>
                  <el-dropdown-item command="status" :disabled="row.id === auth.userId">
                    {{ row.status === 'ACTIVE' ? '停用账号' : '启用账号' }}
                  </el-dropdown-item>
                  <el-dropdown-item command="reset" divided>重置密码</el-dropdown-item>
                  <el-dropdown-item command="delete" :disabled="row.id === auth.userId" divided>
                    <span class="danger-text">删除账号</span>
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>
    </template>

    <template v-else>
      <el-table v-loading="loading" :data="roles" size="small">
        <el-table-column label="角色" min-width="170">
          <template #default="{ row }">
            <div class="who__name">
              {{ row.name }}
              <span v-if="row.builtin" class="mini">内置</span>
            </div>
            <code class="mono role__code">{{ row.code }}</code>
          </template>
        </el-table-column>
        <el-table-column label="说明" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.description">{{ row.description }}</span>
            <span v-else class="dash">—</span>
          </template>
        </el-table-column>
        <el-table-column label="用户数" width="90">
          <template #default="{ row }">
            <span class="num">{{ row.userCount }}</span>
            <span class="unit">人</span>
          </template>
        </el-table-column>
        <el-table-column label="权限" min-width="300">
          <template #default="{ row }">
            <span v-if="row.code === 'ADMIN'" class="all-perm">全部权限（不受清单限制）</span>
            <template v-else-if="row.permissions.length">
              <!--
                六个码 + 「等 N 项」必须同一行。原先让它自然换行，21 项的
                OPERATOR 在 1600px 下会折成两行，把行高从 44px 撑到 76px，
                三行数据看起来像六行；而那个折下去的还是"等 21 项"这个
                最该被看见的补充说明。
              -->
              <div class="perms">
                <span v-for="c in row.permissions.slice(0, 6)" :key="c" class="perm">{{ c }}</span>
                <span v-if="row.permissions.length > 6" class="perms__more">
                  +{{ row.permissions.length - 6 }}
                </span>
              </div>
            </template>
            <span v-else class="dash">未分配权限</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" :disabled="!canManage" @click="openEditRole(row)">
              配置权限
            </el-button>
            <el-button
              link
              type="danger"
              size="small"
              :disabled="!canManage || row.builtin"
              @click="doDeleteRole(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </template>

    <!-- 用户表单 -->
    <el-dialog
      v-model="userDialog"
      :title="editing ? `编辑用户：${editing.username}` : '新增用户'"
      width="520px"
    >
      <el-form label-width="90px">
        <el-form-item label="登录名">
          <el-input v-model="form.username" :disabled="!!editing" placeholder="英文或数字，登录时用" />
        </el-form-item>
        <el-form-item v-if="!editing" label="初始密码">
          <el-input v-model="form.password" type="password" show-password placeholder="至少 6 位，不能全是数字" />
          <div class="hint">对方首次登录后会被要求改密。</div>
        </el-form-item>
        <el-form-item label="姓名">
          <el-input v-model="form.displayName" placeholder="留空则用登录名" />
        </el-form-item>
        <el-form-item label="手机">
          <el-input v-model="form.phone" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" placeholder="这是谁的号、用来干什么" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="form.roleCodes" multiple style="width: 100%" placeholder="至少选一个">
            <el-option v-for="r in roles" :key="r.code" :label="`${r.name}（${r.code}）`" :value="r.code" />
          </el-select>
        </el-form-item>
        <!--
          AI 总管的名字：只在建号时填，改名字走「AI 身份」页那个入口。
          留空就让后端按顺序表挑一个没人用的 —— 不强迫管理员每次都起名，
          但给了"张三是小北、李四是小满"这种一次定下来的机会。
        -->
        <el-form-item v-if="!editing" label="AI 总管叫">
          <el-input v-model="form.aiName" maxlength="16" placeholder="留空自动挑一个，如 小北" />
          <div class="hint">这个名字会出现在对话开头、微信回话落款里。之后用户自己也能改。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="userDialog = false">取消</el-button>
        <el-button type="primary" @click="submitUser">保存</el-button>
      </template>
    </el-dialog>

    <!-- 绑定微信 -->
    <el-dialog v-model="bindDlg" :title="`绑定微信：${bindTarget?.displayName || bindTarget?.username || ''}`" width="520px">
      <div class="tip tip--info">
        绑定之后，这个人从那个微信发消息，用的是<b>他自己的 AI 总管</b> ——
        职责、性格、规则都是他自己的那一份，与别人的互不影响。不绑也能用，只是会用兜底身份回复。
      </div>
      <el-form label-width="90px">
        <el-form-item label="微信">
          <el-select
            v-model="bindChoice"
            clearable
            filterable
            placeholder="不选 = 解绑"
            style="width: 100%"
            :no-data-text="whitelist.length ? '没有匹配的' : '还没有任何微信成员，先去「微信连接」让人给你发一条消息'"
          >
            <el-option
              v-for="w in whitelist"
              :key="w.id"
              :value="w.id"
              :label="whitelistLabel(w)"
            >
              <div class="opt">
                <span>{{ whitelistLabel(w) }}</span>
                <span class="opt-note">{{ whitelistHint(w) }}</span>
              </div>
            </el-option>
          </el-select>
        </el-form-item>
      </el-form>
      <div
        v-if="bindChoice != null && whitelist.find((w) => w.id === bindChoice)?.userId != null
          && whitelist.find((w) => w.id === bindChoice)!.userId !== bindTarget?.id"
        class="tip tip--warn"
      >
        <b>这个微信已经绑了别人。</b>保存会把它改绑到当前这个人身上 ——
        原来那位会退回兜底身份。一个微信只能对一个人。
      </div>
      <template #footer>
        <el-button @click="bindDlg = false">取消</el-button>
        <el-button type="primary" :loading="binding" @click="submitBind">保存</el-button>
      </template>
    </el-dialog>

    <!-- 角色表单 -->
    <el-dialog
      v-model="roleDialog"
      :title="editingRole ? `配置角色：${editingRole.name}` : '新增角色'"
      width="680px"
    >
      <el-form label-width="90px">
        <el-form-item label="角色码">
          <el-input v-model="roleForm.code" :disabled="!!editingRole" placeholder="如 OPS，一律转大写" />
        </el-form-item>
        <el-form-item label="角色名">
          <el-input v-model="roleForm.name" placeholder="给人看的名字" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="roleForm.description" />
        </el-form-item>
        <el-form-item label="权限">
          <div class="perm-box">
            <div v-for="g in permissionGroups" :key="g.group" class="perm-group">
              <div class="perm-group-title">{{ groupLabel(g.group) }}</div>
              <el-checkbox-group v-model="roleForm.permissions">
                <el-checkbox v-for="p in g.items" :key="p.code" :value="p.code">
                  {{ p.name }}
                  <span class="perm-code">{{ p.code }}</span>
                </el-checkbox>
              </el-checkbox-group>
            </div>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="roleDialog = false">取消</el-button>
        <el-button type="primary" @click="submitRole">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 工具条 */
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}
.chips {
  display: flex;
  gap: 6px;
}
.chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
  background: var(--bg-surface);
  color: var(--ink-600);
  font-size: var(--text-sm);
  cursor: pointer;
  transition: all 0.15s;
}
.chip:hover {
  border-color: var(--brand-200);
  color: var(--brand-600);
}
.chip.is-active {
  background: var(--brand-50);
  border-color: var(--brand-200);
  color: var(--brand-700);
  font-weight: 600;
}
.chip .n {
  font-size: 11px;
  font-weight: 500;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.chip.is-active .n {
  color: var(--brand-600);
}
.toolbar__right {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.toolbar__search {
  width: 236px;
}

.notice {
  padding: 6px 10px;
  background: var(--info-bg);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  color: var(--info-dark);
}

.summary {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.summary b {
  color: var(--ink-800);
  font-variant-numeric: tabular-nums;
}
.summary .dot {
  color: var(--ink-300);
}

/* ------------------------------------------------------------------ 账号单元格 */
.who {
  display: flex;
  align-items: center;
  gap: 9px;
}
/* 头像给 ID 取模上色：列表里靠颜色认人比靠读名字快，
   但它是纯装饰，不能承载"这个人是管理员"这类信息 */
.avatar {
  flex: none;
  width: 28px;
  height: 28px;
  border-radius: var(--radius-full);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--bg-surface);
}
.avatar--a {
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
}
.avatar--b {
  background: linear-gradient(135deg, var(--success), var(--success-dark));
}
.avatar--c {
  background: linear-gradient(135deg, var(--warning), var(--warning-dark));
}
.avatar--d {
  background: linear-gradient(135deg, var(--violet-500), var(--violet-700));
}
.avatar--e {
  background: linear-gradient(135deg, var(--teal-500), var(--teal-700));
}
.who__text {
  min-width: 0;
}
.who__name {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: var(--text-base);
  color: var(--ink-900);
  font-weight: 500;
  line-height: 1.35;
}
.who__sub {
  font-size: 11px;
  color: var(--ink-400);
  font-family: var(--font-mono);
  line-height: 1.2;
}

/* 小标记统一成 10px 的方角胶囊，不用 el-tag —— 一列里堆两三个 tag 会显得比数据还重 */
.mini {
  font-size: 10px;
  line-height: 15px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-500);
  font-weight: 500;
  flex: none;
}
.mini--me {
  background: var(--brand-50);
  color: var(--brand-600);
}
.mini--lead {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.mini--warn {
  background: var(--warning-bg);
  color: var(--warning-dark);
  margin-left: 4px;
}

.role {
  display: inline-block;
  margin-right: 4px;
  padding: 0 6px;
  line-height: 18px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-600);
  font-size: 11px;
}
.role--admin {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.role__code {
  font-size: 10px;
  color: var(--ink-400);
}

.wx {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: var(--text-xs);
  color: var(--ink-700);
}
.wx__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--success);
  flex: none;
}

.state {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: var(--text-xs);
}
.state__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex: none;
}
.state--on {
  color: var(--success-dark);
}
.state--on .state__dot {
  background: var(--success);
}
.state--off {
  color: var(--ink-500);
}
.state--off .state__dot {
  background: var(--ink-300);
}

.num {
  font-variant-numeric: tabular-nums;
  font-size: var(--text-xs);
  color: var(--ink-600);
}
.dash {
  color: var(--ink-300);
  font-size: var(--text-xs);
}
.more {
  margin-left: 6px;
  padding: 0 4px;
}
.danger-text {
  color: var(--danger);
}

.all-perm {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
/* 权限码单行不折。运算符角色有 21 项，允许折行会把行高翻倍 */
.perms {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: nowrap;
  overflow: hidden;
}
.perm {
  flex: none;
  padding: 0 5px;
  line-height: 17px;
  border-radius: 4px;
  background: var(--ink-50);
  border: 1px solid var(--border);
  color: var(--ink-500);
  font-size: 10px;
  font-family: var(--font-mono);
  white-space: nowrap;
}
.perms__more {
  flex: none;
  font-size: 10px;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.unit {
  margin-left: 2px;
  font-size: 10px;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 弹窗内 */
.hint {
  color: var(--ink-500);
  font-size: var(--text-xs);
  margin-top: 4px;
}
.tip {
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  line-height: 1.7;
  margin-bottom: var(--space-3);
}
.tip--info {
  background: var(--info-bg);
  border: 1px solid var(--border);
  color: var(--ink-600);
}
.tip--warn {
  background: var(--warning-bg);
  border: 1px solid var(--border-warn);
  color: var(--warning-dark);
  margin-bottom: 0;
}

.perm-box {
  max-height: 380px;
  overflow-y: auto;
  width: 100%;
}
.perm-group {
  margin-bottom: 14px;
}
.perm-group-title {
  font-weight: 600;
  font-size: var(--text-xs);
  margin-bottom: 4px;
  color: var(--ink-900);
}
.perm-code {
  color: var(--ink-300);
  font-size: 10px;
  margin-left: 4px;
  font-family: var(--font-mono);
}

.opt {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}
.opt-note {
  color: var(--ink-400);
  font-size: 11px;
  font-family: var(--font-mono);
}
</style>
