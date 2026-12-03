<template>
  <div>
    <!-- 顶部：一行说清有几个项目、几条硬规则 -->
    <div class="bar">
      <div class="bar-left">
        <el-tag v-for="t in typeTags" :key="t.label" :type="t.type" effect="light" round>
          {{ t.label }} {{ t.count }}
        </el-tag>
        <span class="hint">项目工作区必须是 WSL 原生路径，Windows 映射路径一律拒绝</span>
      </div>
      <el-button type="primary" @click="openCreate">注册项目</el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px">
      同一个工作副本只能属于一个项目 —— 两个项目指向同一路径时，Agent 的改动会互相污染，
      所以路径做了唯一约束。删除项目只删注册记录，<b>磁盘上的代码不动</b>。
    </el-alert>

    <div v-loading="loading" class="grid">
      <div v-for="p in projects" :key="p.id" class="pcard">
        <div class="pc-head">
          <div>
            <span class="pc-name">{{ p.name }}</span>
            <el-tag size="small" effect="plain" style="margin-left: 8px">{{ p.projectNo }}</el-tag>
            <el-tag v-if="p.status !== 'ACTIVE'" size="small" type="info" style="margin-left: 6px">已归档</el-tag>
          </div>
          <div class="pc-actions">
            <el-button link type="primary" size="small" @click="openEdit(p)">配置</el-button>
            <el-button link size="small" @click="onProbe(p)">探查</el-button>
            <el-button link size="small" @click="openWorktrees(p)">工作区</el-button>
            <el-button link type="danger" size="small" @click="onDelete(p)">删除</el-button>
          </div>
        </div>

        <div class="pc-desc">{{ p.description || '（没有描述）' }}</div>

        <div class="kv"><span>类型</span><code>{{ p.projectType }}</code></div>
        <div class="kv"><span>路径</span><code class="path">{{ p.localPath }}</code></div>
        <div class="kv"><span>分支</span><code>{{ p.defaultBranch }}</code></div>
        <div class="kv">
          <span>环境</span>
          <span class="env">
            <el-tag v-if="p.jdkVersion" size="small" effect="plain">JDK {{ p.jdkVersion }}</el-tag>
            <el-tag v-if="p.nodeVersion" size="small" effect="plain">Node {{ p.nodeVersion }}</el-tag>
            <span v-if="!p.jdkVersion && !p.nodeVersion" class="muted">跟随系统默认</span>
          </span>
        </div>
        <div class="kv"><span>构建</span><code class="cmd">{{ p.buildCommand || '—' }}</code></div>
        <div class="kv"><span>测试</span><code class="cmd">{{ p.testCommand || '—' }}</code></div>
        <div class="kv">
          <span>负责人</span>
          <el-select
            :model-value="p.ownerUserId ?? null"
            size="small"
            clearable
            filterable
            placeholder="公共项目（所有人可见）"
            style="width: 190px"
            :disabled="!canManage"
            @change="(v: number | null) => onOwnerChange(p, v)"
          >
            <el-option
              v-for="u in members"
              :key="u.id"
              :value="u.id"
              :label="u.displayName || u.username"
            />
          </el-select>
          <span class="muted tiny" style="margin-left: 6px">
            {{ p.ownerUserId ? '只有他能派这个项目的活' : '公共项目，所有人可见' }}
          </span>
        </div>
        <div class="kv">
          <span>任务</span>
          <span>
            共 {{ p.taskTotal }} · 成功 {{ p.taskSuccess }}
            <span v-if="p.taskTotal > 0" class="muted">
              （{{ Math.round((p.taskSuccess / p.taskTotal) * 100) }}%）
            </span>
          </span>
        </div>

        <div v-if="probes[p.id]" class="probe">
          <div class="probe-row">
            <span :class="probes[p.id].exists ? 'ok' : 'bad'">
              {{ probes[p.id].exists ? '✓ 目录存在' : '✗ 目录不存在' }}
            </span>
            <span v-if="probes[p.id].exists" :class="probes[p.id].gitRepo ? 'ok' : 'warn'">
              {{ probes[p.id].gitRepo ? '✓ Git 仓库' : '! 不是 Git 仓库' }}
            </span>
            <span v-if="probes[p.id].hasPom" class="ok">✓ pom.xml</span>
            <span v-if="probes[p.id].hasPackageJson" class="ok">✓ package.json</span>
          </div>
          <div v-if="probes[p.id].subModulesWithPom?.length" class="probe-sub">
            根目录没有 pom.xml，但子模块有：{{ probes[p.id].subModulesWithPom!.join('、') }}
          </div>
          <div class="probe-msg">{{ probes[p.id].message }}</div>
        </div>
      </div>

      <div v-if="!loading && !projects.length" class="empty">
        还没有注册项目。点右上角「注册项目」开始 —— 注册后任务才能指定在哪个项目里改代码。
      </div>
    </div>

    <!-- 新建/编辑 -->
    <el-dialog v-model="dlg" :title="editing ? '项目配置' : '注册项目'" width="720px">
      <el-form label-width="110px">
        <el-form-item label="项目编号" required>
          <el-input v-model="form.projectNo" :disabled="!!editing" placeholder="如 PMS" style="width: 200px" />
          <span class="tip">用于任务命名与 Worktree 目录名，注册后不可改</span>
        </el-form-item>
        <el-form-item label="项目名称" required>
          <el-input v-model="form.name" placeholder="如 明景 PMS" />
        </el-form-item>
        <el-form-item label="项目类型">
          <el-select v-model="form.projectType" style="width: 200px">
            <el-option v-for="t in types" :key="t" :value="t" :label="t" />
          </el-select>
          <span class="tip">决定默认构建/测试命令</span>
        </el-form-item>
        <el-form-item label="本地路径" required>
          <el-input v-model="form.localPath" placeholder="/home/wangchong/projects/mgiot-pms" />
          <div class="tip">
            必须是 WSL Linux 绝对路径。不接受 <code>Z:\</code>、<code>\\wsl.localhost\</code>、
            <code>/mnt/</code> —— 那是 Windows 挂载，权限语义不对、性能差，也跑不了 git worktree。
          </div>
        </el-form-item>
        <el-form-item label="Git 地址">
          <el-input v-model="form.gitUrl" placeholder="git@gitlab.example.com:mk/end/mgiot-pms.git" />
        </el-form-item>
        <el-form-item label="默认分支">
          <el-input v-model="form.defaultBranch" style="width: 200px" />
        </el-form-item>
        <el-form-item label="技术栈">
          <el-input v-model="form.techStack" placeholder="java17,spring-boot3,mybatis-plus,vue3" />
        </el-form-item>
        <el-form-item label="JDK / Node">
          <el-input v-model="form.jdkVersion" placeholder="17" style="width: 110px" />
          <el-input v-model="form.nodeVersion" placeholder="22" style="width: 110px; margin-left: 8px" />
          <span class="tip">可为空。与 Hub 自身的 JDK 无关，按项目实际环境填</span>
        </el-form-item>
        <el-form-item label="构建命令">
          <el-input v-model="form.buildCommand" placeholder="留空则按项目类型取默认值" />
        </el-form-item>
        <el-form-item label="测试命令">
          <el-input v-model="form.testCommand" placeholder="留空则按项目类型取默认值" />
        </el-form-item>
        <el-form-item label="规则文件">
          <el-input v-model="form.rulesFile" placeholder="/home/wangchong/projects/mgiot-pms/AGENTS.md" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="form.description" type="textarea" :rows="3" />
        </el-form-item>
      </el-form>

      <!-- 已有项目才显示执行策略，新建时还没 id -->
      <template v-if="editing">
        <el-divider content-position="left">执行策略</el-divider>
        <div class="policy">
          <div v-for="(item, key) in policyLabels" :key="key" class="policy-row">
            <el-switch
              :model-value="policy[key]"
              @change="(v: string | number | boolean) => onTogglePolicy(key, !!v)"
            />
            <span class="policy-name">{{ item }}</span>
            <span class="policy-risk" :class="riskClass(key)">{{ riskHint(key) }}</span>
          </div>
        </div>
        <div class="tip" style="margin-top: 8px">
          这三项默认值就是需求里的默认值：允许本地提交、<b>不允许</b> push、<b>不允许</b>合并主分支。
          改它们要明确知道后果。
        </div>
      </template>

      <template #footer>
        <el-button @click="dlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSave">保存</el-button>
      </template>
    </el-dialog>

    <!-- 任务工作区：每个任务一个独立 Git Worktree，互不干扰 -->
    <el-dialog v-model="wtDlg" title="任务工作区（Git Worktree）" width="780px">
      <div class="wt-head">
        <span class="muted">
          每个任务一个独立工作副本，共享同一个 .git 对象库 —— 起一个只要几百毫秒，
          而且两个 Agent 同时改代码也不会互相污染。
        </span>
        <el-button size="small" :loading="wtLoading" @click="loadWorktrees">刷新</el-button>
      </div>

      <el-table :data="worktrees" size="small" v-loading="wtLoading" style="margin-top: 10px">
        <el-table-column prop="branch" label="分支" width="200">
          <template #default="{ row }">
            <code>{{ row.branch || '(分离 HEAD)' }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="path" label="路径">
          <template #default="{ row }">
            <code class="path">{{ row.path }}</code>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button
              v-if="row.branch && row.branch.startsWith('task/')"
              link
              type="danger"
              size="small"
              @click="onRemoveWorktree(row)"
            >
              清理
            </el-button>
            <span v-else class="muted tiny">主副本</span>
          </template>
        </el-table-column>
      </el-table>

      <div class="wt-new">
        <el-input v-model="newTaskNo" placeholder="任务号，如 TASK-10001" size="small" style="width: 200px" />
        <el-button size="small" type="primary" :loading="wtCreating" @click="onCreateWorktree">
          为这个任务开工作区
        </el-button>
        <span class="muted tiny">
          会在 ~/ai-hub/worktrees/ 下建目录，分支名 task/&lt;任务号&gt;
        </span>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listProjects, createProject, updateProject, deleteProject, probeProject, listProjectTypes,
  getProject, saveProjectConfig, setProjectOwner,
  type ProjectView, type ProjectProbe
} from '@/api/project'
import {
  listWorktrees, createWorktree, removeWorktree,
  type WorktreeInfo
} from '@/api/runtime'
import { listUserPicker, type PickableUser } from '@/api/user'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()

const projects = ref<ProjectView[]>([])
const types = ref<string[]>([])
/** 负责人下拉的候选。只有团队长能改负责人，成员看到的列表里也就只有他自己。 */
const members = ref<PickableUser[]>([])
const canManage = computed(() => auth.isAdmin || auth.permissions.includes('project:manage'))
const loading = ref(false)
const saving = ref(false)
const dlg = ref(false)
const editing = ref<ProjectView | null>(null)
const probes = reactive<Record<number, ProjectProbe>>({})
const policy = reactive<Record<string, boolean>>({})

const policyLabels: Record<string, string> = {
  useWorktree: '每个任务使用独立 Git Worktree',
  allowLocalCommit: '允许 Agent 创建本地提交',
  allowPush: '允许自动 push 到远端',
  allowMergeMain: '允许合并到主分支',
  allowDeploy: '允许自动部署'
}

const form = reactive<Partial<ProjectView>>({
  projectNo: '', name: '', description: '', projectType: 'JAVA_MAVEN',
  localPath: '', gitUrl: '', defaultBranch: 'main', techStack: '',
  jdkVersion: '', nodeVersion: '', buildCommand: '', testCommand: '', rulesFile: ''
})

const typeTags = computed(() => {
  const count: Record<string, number> = {}
  for (const p of projects.value) count[p.projectType] = (count[p.projectType] ?? 0) + 1
  return Object.entries(count).map(([label, c]) => ({
    label, count: c, type: 'info' as const
  }))
})

async function load() {
  loading.value = true
  try {
    projects.value = await listProjects()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editing.value = null
  Object.assign(form, {
    projectNo: '', name: '', description: '', projectType: 'JAVA_MAVEN',
    localPath: '', gitUrl: '', defaultBranch: 'main', techStack: '',
    jdkVersion: '', nodeVersion: '', buildCommand: '', testCommand: '', rulesFile: ''
  })
  dlg.value = true
}

async function openEdit(p: ProjectView) {
  editing.value = p
  Object.assign(form, p)
  try {
    const d = await getProject(p.id)
    Object.keys(policy).forEach((k) => delete policy[k])
    Object.assign(policy, d.policy)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
  dlg.value = true
}

async function onSave() {
  saving.value = true
  try {
    if (editing.value) {
      await updateProject(editing.value.id, { ...form })
      ElMessage.success('已保存')
    } else {
      await createProject({ ...form })
      ElMessage.success('项目已注册')
    }
    dlg.value = false
    await load()
  } catch (e) {
    // 后端的路径校验错误本身就写清了原因，直接展示，不要包一层"操作失败"
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function onProbe(p: ProjectView) {
  try {
    probes[p.id] = await probeProject(p.id)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onDelete(p: ProjectView) {
  try {
    await ElMessageBox.confirm(
      `删除项目【${p.name}】的注册记录？\n\n磁盘上的 ${p.localPath} 不会被删除，只删登记信息。`,
      '确认删除',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteProject(p.id)
    ElMessage.success('已删除注册记录')
    delete probes[p.id]
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------------------------------------------------------- 任务工作区

const wtDlg = ref(false)
const wtLoading = ref(false)
const wtCreating = ref(false)
const worktrees = ref<WorktreeInfo[]>([])
const wtProject = ref<ProjectView | null>(null)
const newTaskNo = ref('')

function openWorktrees(p: ProjectView) {
  wtProject.value = p
  newTaskNo.value = ''
  worktrees.value = []
  wtDlg.value = true
  void loadWorktrees()
}

async function loadWorktrees() {
  if (!wtProject.value) return
  wtLoading.value = true
  try {
    worktrees.value = await listWorktrees(wtProject.value.localPath)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    wtLoading.value = false
  }
}

async function onCreateWorktree() {
  if (!wtProject.value) return
  const taskNo = newTaskNo.value.trim()
  if (!taskNo) {
    ElMessage.warning('先填任务号')
    return
  }
  wtCreating.value = true
  try {
    const r = await createWorktree({ projectPath: wtProject.value.localPath, taskNo, createBranch: true })
    ElMessage.success(`已创建 ${r.path}（分支 ${r.branch}）`)
    newTaskNo.value = ''
    await loadWorktrees()
  } catch (e) {
    // 后端会说清"已存在""不是 Git 仓库"等具体原因，直接展示
    ElMessage.error((e as Error).message)
  } finally {
    wtCreating.value = false
  }
}

async function onRemoveWorktree(row: WorktreeInfo) {
  if (!wtProject.value || !row.branch) return
  // 分支名形如 task/TASK-1，任务号就是斜杠后那段
  const taskNo = row.branch.replace(/^task\//, '')
  try {
    await ElMessageBox.confirm(
      `清理工作区 ${row.path}？\n\n有未提交改动时会被拒绝 —— 那可能是你想留的东西。`,
      '确认清理',
      { type: 'warning', confirmButtonText: '清理', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await removeWorktree(wtProject.value.localPath, taskNo, false)
    ElMessage.success('已清理')
    await loadWorktrees()
  } catch (e) {
    // 有未提交改动时会失败并说明原因；这里再问一次是否强制
    const msg = (e as Error).message
    try {
      await ElMessageBox.confirm(`${msg}\n\n要强制清理吗？强制清理会丢弃这些改动。`, '还有未提交的改动', {
        type: 'error',
        confirmButtonText: '强制清理',
        cancelButtonText: '保留'
      })
    } catch {
      return
    }
    try {
      await removeWorktree(wtProject.value.localPath, taskNo, true)
      ElMessage.success('已强制清理')
      await loadWorktrees()
    } catch (e2) {
      ElMessage.error((e2 as Error).message)
    }
  }
}

async function onTogglePolicy(key: string, value: boolean) {
  if (!editing.value) return
  // 高危开关要二次确认：误开 allowPush 后果比误开别的都严重
  if (value && (key === 'allowPush' || key === 'allowMergeMain' || key === 'allowDeploy')) {
    try {
      await ElMessageBox.confirm(
        `开启「${policyLabels[key]}」后，Agent 可能在你没看过改动的情况下把代码推到远端/合并/部署。\n\n确认开启？`,
        '高危操作',
        { type: 'warning', confirmButtonText: '确认开启', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
  }
  try {
    await saveProjectConfig(editing.value.id, {
      key, value: String(value), type: 'BOOLEAN',
      description: policyLabels[key]
    })
    policy[key] = value
    ElMessage.success('已更新')
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

function riskClass(key: string) {
  return key === 'allowPush' || key === 'allowMergeMain' || key === 'allowDeploy' ? 'risk-high' : 'risk-ok'
}
function riskHint(key: string) {
  if (key === 'allowPush') return '默认关闭：需求禁止未经确认自动 push'
  if (key === 'allowMergeMain') return '默认关闭：需求禁止自动合并主分支'
  if (key === 'allowDeploy') return '默认关闭：需求禁止自动部署生产'
  return ''
}

/**
 * 改负责人。传 null 表示收回成公共项目。
 *
 * 加一步确认：这是一次可见范围变更，取消的人下一刷新就看不到这个项目了，
 * 而列表上看起来只是下拉框换了个人。
 */
async function onOwnerChange(p: ProjectView, userId: number | null) {
  if ((p.ownerUserId ?? null) === (userId ?? null)) return
  const who = members.value.find((u) => u.id === userId)
  try {
    await ElMessageBox.confirm(
      userId == null
        ? `把「${p.name}」收回成公共项目？之后所有人（含还没绑定账号的人）都能看到它。`
        : `把「${p.name}」交给「${who?.displayName || who?.username || userId}」负责？之后只有他（和团队长）能在这个项目里派活。`,
      '改项目负责人',
      { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await setProjectOwner(p.id, userId)
    ElMessage.success('已改负责人')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function loadMembers() {
  try {
    members.value = await listUserPicker()
  } catch {
    // 拉不到成员不该让整个项目页空白：负责人列显示为空，其它照常用
    members.value = []
  }
}

onMounted(async () => {
  try {
    types.value = await listProjectTypes()
  } catch {
    types.value = ['JAVA_MAVEN', 'NODE', 'HYBRID', 'OTHER']
  }
  await load()
  await loadMembers()
})
</script>

<style scoped>
.bar {
  display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;
}
.bar-left { display: flex; gap: 8px; align-items: center; }
.hint { color: var(--ink-500); font-size: 13px; margin-left: 8px; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(420px, 1fr)); gap: 16px; }
.pcard {
  background: var(--bg-surface); border: 1px solid var(--border); border-radius: 8px; padding: 16px;
}
.pc-head { display: flex; justify-content: space-between; align-items: flex-start; }
.pc-name { font-weight: 600; font-size: 16px; }
.pc-actions { display: flex; gap: 2px; }
.pc-desc { color: var(--ink-600); font-size: 13px; margin: 8px 0 12px; }
.kv { display: flex; gap: 8px; font-size: 13px; margin-bottom: 6px; align-items: baseline; }
.kv > span:first-child { flex: 0 0 44px; color: var(--ink-500); }
.kv code { background: var(--bg-subtle); padding: 1px 6px; border-radius: 3px; font-size: 12px; }
.kv code.path { word-break: break-all; }
.kv code.cmd { word-break: break-all; }
.muted { color: var(--ink-300); }
.env { display: inline-flex; gap: 6px; }
.probe {
  margin-top: 12px; padding: 10px; background: var(--bg-subtle); border-radius: 6px; font-size: 12px;
}
.probe-row { display: flex; gap: 12px; flex-wrap: wrap; }
.probe-sub { margin-top: 6px; color: var(--ink-600); }
.probe-msg { margin-top: 6px; color: var(--ink-500); }
.ok { color: var(--success); }
.warn { color: var(--warning); }
.bad { color: var(--danger); }
.empty { grid-column: 1 / -1; text-align: center; color: var(--ink-500); padding: 48px 0; }
.tip { color: var(--ink-500); font-size: 12px; margin-left: 8px; line-height: 1.6; }
.tip code { background: var(--bg-subtle); padding: 1px 4px; border-radius: 3px; }
.policy { display: flex; flex-direction: column; gap: 10px; }
.policy-row { display: flex; align-items: center; gap: 10px; }
.policy-name { font-size: 13px; }
.policy-risk { font-size: 12px; margin-left: auto; }
.risk-high { color: var(--warning); }
.risk-ok { color: var(--ink-500); }

.wt-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
.wt-new {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--border);
}
.tiny { font-size: 12px; }
</style>
