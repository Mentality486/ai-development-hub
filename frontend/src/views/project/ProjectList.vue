<template>
  <div class="page">
    <!-- 顶部：一行说清有几个项目、几条硬规则 -->
    <div class="bar">
      <div class="bar__left">
        <span v-for="t in typeTags" :key="t.label" class="chip chip--static">
          {{ t.label }}<b class="n">{{ t.count }}</b>
        </span>
        <span class="bar__hint">工作区必须是 WSL 原生路径</span>
      </div>
      <el-button type="primary" @click="openCreate">注册项目</el-button>
    </div>

    <p class="note">
      同一个工作副本只能属于一个项目 —— 两个项目指向同一路径时，Agent 的改动会互相污染，所以路径做了唯一约束。
      删除项目只删注册记录，<b>磁盘上的代码不动</b>。
    </p>

    <div v-loading="loading" class="grid">
      <article v-for="p in projects" :key="p.id" class="card">
        <header class="card__head">
          <div class="card__id">
            <span class="card__mark">{{ initial(p.name) }}</span>
            <div class="card__names">
              <h3 class="card__name">{{ p.name }}</h3>
              <div class="card__no">
                <span class="mono">{{ p.projectNo }}</span>
                <span class="pill pill--mute">{{ p.projectType }}</span>
                <span v-if="p.status !== 'ACTIVE'" class="pill pill--mute">已归档</span>
              </div>
            </div>
          </div>
          <div class="card__act">
            <el-button text size="small" @click="openEdit(p)">配置</el-button>
            <el-button text size="small" @click="onProbe(p)">探查</el-button>
            <el-button text size="small" @click="openWorktrees(p)">工作区</el-button>
            <el-dropdown trigger="click" @command="(c: string) => onMore(c, p)">
              <el-button text size="small" class="more"><el-icon><MoreFilled /></el-icon></el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="delete" divided class="danger-text">删除注册记录</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </header>

        <p class="card__desc">{{ p.description || '（没有描述）' }}</p>

        <dl class="kv">
          <dt>路径</dt>
          <dd><code class="path">{{ p.localPath }}</code></dd>
          <dt>分支</dt>
          <dd><code>{{ p.defaultBranch }}</code></dd>
          <dt>环境</dt>
          <dd class="kv__env">
            <span v-if="p.jdkVersion" class="pill pill--mute">JDK {{ p.jdkVersion }}</span>
            <span v-if="p.nodeVersion" class="pill pill--mute">Node {{ p.nodeVersion }}</span>
            <span v-if="!p.jdkVersion && !p.nodeVersion" class="dash">跟随系统默认</span>
          </dd>
          <dt>构建</dt>
          <dd><code class="cmd">{{ p.buildCommand || '—' }}</code></dd>
          <dt>测试</dt>
          <dd><code class="cmd">{{ p.testCommand || '—' }}</code></dd>
        </dl>

        <div class="owner">
          <span class="owner__lb">负责人</span>
          <el-select
            :model-value="p.ownerUserId ?? null"
            size="small"
            clearable
            filterable
            placeholder="公共项目（所有人可见）"
            style="width: 178px"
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
          <span class="owner__hint">{{ p.ownerUserId ? '只有他能派这个项目的活' : '公共项目，所有人可见' }}</span>
        </div>

        <!-- 任务量与成功率放一起：单独看"共 N 个"没有信息量，配一个比例条才有 -->
        <div class="done">
          <span class="done__lb">任务</span>
          <span class="done__v">{{ p.taskSuccess }}<i>/{{ p.taskTotal }}</i></span>
          <div class="done__track">
            <div class="done__fill" :style="{ width: rateOf(p) + '%' }" :class="{ 'is-zero': !p.taskTotal }" />
          </div>
          <span class="done__pct" :class="{ 'is-zero': !p.taskTotal }">
            {{ p.taskTotal ? Math.round(rateOf(p)) + '%' : '—' }}
          </span>
        </div>

        <div v-if="probes[p.id]" class="probe">
          <div class="probe__row">
            <span class="probe__i" :class="probes[p.id].exists ? 'is-ok' : 'is-bad'">
              {{ probes[p.id].exists ? '目录存在' : '目录不存在' }}
            </span>
            <span v-if="probes[p.id].exists" class="probe__i" :class="probes[p.id].gitRepo ? 'is-ok' : 'is-warn'">
              {{ probes[p.id].gitRepo ? 'Git 仓库' : '不是 Git 仓库' }}
            </span>
            <span v-if="probes[p.id].hasPom" class="probe__i is-ok">pom.xml</span>
            <span v-if="probes[p.id].hasPackageJson" class="probe__i is-ok">package.json</span>
          </div>
          <div v-if="probes[p.id].subModulesWithPom?.length" class="probe__sub">
            根目录没有 pom.xml，但子模块有：{{ probes[p.id].subModulesWithPom!.join('、') }}
          </div>
          <div class="probe__msg">{{ probes[p.id].message }}</div>
        </div>
      </article>

      <div v-if="!loading && !projects.length" class="blank">
        <div class="blank__mark">＋</div>
        <p class="blank__t">还没有注册项目</p>
        <p class="blank__d">注册后任务才能指定在哪个项目里改代码 —— 每个项目对应磁盘上一个真实的仓库。</p>
        <el-button type="primary" size="small" @click="openCreate">注册第一个项目</el-button>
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
        <el-form-item label="Git 地址">
          <el-input v-model="form.gitUrl" placeholder="git@gitlab.example.com:mk/end/mgiot-pms.git">
            <template #append>
              <el-button :disabled="!canManage || cloning" @click="openClone">拉取到本地</el-button>
            </template>
          </el-input>
          <div class="tip">
            本地还没有代码时：先填这个地址，再点「拉取到本地」把仓库克隆下来。
            只支持 http(s)、ssh、git 协议，不支持服务器上的本地路径。
          </div>
        </el-form-item>
        <el-form-item label="本地路径" required>
          <el-input v-model="form.localPath" placeholder="/home/wangchong/projects/mgiot-pms">
            <template #append>
              <el-button @click="openBrowse(form.localPath ?? '')">选择目录</el-button>
            </template>
          </el-input>
          <div class="tip">
            必须是 WSL Linux 绝对路径。不接受 <code>Z:\</code>、<code>\\wsl.localhost\</code>、
            <code>/mnt/</code> —— 那是 Windows 挂载，权限语义不对、性能差，也跑不了 git worktree。
            <br />
            选择器只能浏览主目录之下；项目放在别处请直接把完整路径粘进来。
          </div>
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
        <div class="dlg-sub">执行策略</div>
        <div class="policy">
          <div v-for="(item, key) in policyLabels" :key="key" class="policy__row">
            <el-switch
              :model-value="policy[key]"
              @change="(v: string | number | boolean) => onTogglePolicy(key, !!v)"
            />
            <span class="policy__name">{{ item }}</span>
            <span class="policy__risk" :class="riskClass(key)">{{ riskHint(key) }}</span>
          </div>
        </div>
        <div class="tip tip--block">
          这三项默认值就是需求里的默认值：允许本地提交、<b>不允许</b> push、<b>不允许</b>合并主分支。
          改它们要明确知道后果。
        </div>
      </template>

      <template #footer>
        <el-button @click="dlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSave">保存</el-button>
      </template>
    </el-dialog>

    <!-- 目录选择器 -->
    <el-dialog v-model="fsDlg" title="选择本地目录" width="640px" append-to-body>
      <div class="fs-bar">
        <el-button size="small" :disabled="!fsPath || fsPath === fsRoot" @click="openBrowse(fsParent || '')">
          上一级
        </el-button>
        <el-input v-model="fsJump" size="small" placeholder="直接输入路径后回车" @keyup.enter="openBrowse(fsJump)">
          <template #prepend><span class="fs-bar__now">{{ fsRoot }}</span></template>
        </el-input>
      </div>

      <div class="fs-path">{{ fsPath || '（加载中）' }}</div>

      <div class="fs-list" v-loading="fsLoading">
        <div v-if="fsMessage" class="fs-msg">{{ fsMessage }}</div>
        <div
          v-for="d in fsDirs"
          :key="d.path"
          class="fs-item"
          @click="openBrowse(d.path)"
        >
          <span class="fs-item__name">{{ d.name }}</span>
          <span v-if="d.git" class="fs-item__git">Git 仓库</span>
          <span class="fs-item__go">进入 →</span>
        </div>
        <div v-if="!fsLoading && !fsDirs.length && !fsMessage" class="fs-msg">
          这个目录下没有子目录。
        </div>
      </div>

      <template #footer>
        <el-button @click="fsDlg = false">取消</el-button>
        <el-button type="primary" :disabled="!fsPath" @click="pickDir">选这个目录</el-button>
      </template>
    </el-dialog>

    <!-- 克隆进度 -->
    <el-dialog v-model="cloneDlg" title="从远程拉取仓库" width="620px" append-to-body :close-on-click-modal="false">
      <el-form label-width="90px">
        <el-form-item label="Git 地址">
          <el-input v-model="cloneForm.gitUrl" placeholder="git@gitlab.example.com:mk/end/mgiot-pms.git" />
        </el-form-item>
        <el-form-item label="克隆到">
          <el-input v-model="cloneForm.localPath" placeholder="/home/wangchong/projects/mgiot-pms">
            <template #append>
              <el-button @click="openBrowse(cloneForm.localPath, 'clone')">选择</el-button>
            </template>
          </el-input>
          <div class="tip">
            只有本地还没有这份代码时才会拉取。目录已经是 Git 仓库的话直接跳过，不覆盖、不报错，
            前提是那个仓库的远程地址和你填的一致。
          </div>
        </el-form-item>
        <el-form-item label="分支">
          <el-input v-model="cloneForm.branch" style="width: 200px" placeholder="留空用远端默认分支" />
        </el-form-item>
      </el-form>

      <!-- 日志区：让用户看见 Receiving objects 在动，就知道没卡死 -->
      <div v-if="cloneLog.length" class="clone-log">
        <div v-for="(l, i) in cloneLog" :key="i" class="clone-log__line">{{ l }}</div>
      </div>
      <div v-if="cloneError" class="clone-err">{{ cloneError }}</div>

      <template #footer>
        <el-button @click="cloneDlg = false">{{ cloneDone ? '关闭' : '后台继续' }}</el-button>
        <el-button
          v-if="!cloneDone"
          type="primary"
          :loading="cloning"
          :disabled="!cloneForm.gitUrl || !cloneForm.localPath || cloning"
          @click="startClone"
        >
          {{ cloning ? '克隆中…' : '开始克隆' }}
        </el-button>
        <el-button v-else type="primary" @click="applyClone">用这个路径注册</el-button>
      </template>
    </el-dialog>

    <!-- 任务工作区：每个任务一个独立 Git Worktree，互不干扰 -->
    <el-dialog v-model="wtDlg" title="任务工作区（Git Worktree）" width="780px">
      <div class="wt-head">
        <span class="wt-head__t">
          每个任务一个独立工作副本，共享同一个 .git 对象库 —— 起一个只要几百毫秒，
          而且两个 Agent 同时改代码也不会互相污染。
        </span>
        <el-button size="small" :loading="wtLoading" @click="loadWorktrees">刷新</el-button>
      </div>

      <el-table :data="worktrees" size="small" v-loading="wtLoading" style="margin-top: 10px">
        <el-table-column prop="branch" label="分支" width="200">
          <template #default="{ row }">
            <code class="mono">{{ row.branch || '(分离 HEAD)' }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="path" label="路径">
          <template #default="{ row }">
            <code class="path">{{ row.path }}</code>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110" align="right">
          <template #default="{ row }">
            <el-button
              v-if="row.branch && row.branch.startsWith('task/')"
              text
              size="small"
              class="danger-text"
              @click="onRemoveWorktree(row)"
            >
              清理
            </el-button>
            <span v-else class="dash">主副本</span>
          </template>
        </el-table-column>
      </el-table>

      <div class="wt-new">
        <el-input v-model="newTaskNo" placeholder="任务号，如 TASK-10001" size="small" style="width: 190px" />
        <el-button size="small" type="primary" :loading="wtCreating" @click="onCreateWorktree">
          为这个任务开工作区
        </el-button>
        <span class="wt-new__hint">会在 ~/ai-hub/worktrees/ 下建目录，分支名 task/&lt;任务号&gt;</span>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { MoreFilled } from '@element-plus/icons-vue'
import {
  listProjects, createProject, updateProject, deleteProject, probeProject, listProjectTypes,
  getProject, saveProjectConfig, setProjectOwner,
  browseDirs, startProjectClone, getProjectClone,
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
  allowMergeMain: '允许自动合并回默认分支',
  allowDeploy: '允许自动部署'
}

const form = reactive<Partial<ProjectView>>({
  projectNo: '', name: '', description: '', projectType: 'JAVA_MAVEN',
  localPath: '', gitUrl: '', defaultBranch: 'main', techStack: '',
  jdkVersion: '', nodeVersion: '', buildCommand: '', testCommand: '', rulesFile: ''
})

// ---------------------------------------------------------------- 目录选择器

interface DirEntry { name: string; path: string; git: boolean }
interface DirListing {
  path: string; parent: string | null; root: string; dirs: DirEntry[]; message?: string
}

const fsDlg = ref(false)
const fsLoading = ref(false)
const fsPath = ref('')
const fsParent = ref<string | null>(null)
const fsRoot = ref('')
const fsJump = ref('')
const fsDirs = ref<DirEntry[]>([])
const fsMessage = ref('')
/**
 * 选中后写回哪里：'form' 是主表单的本地路径，'clone' 是克隆对话框的目标路径。
 * 两个对话框共用一个选择器，靠这个变量决定回填目标，避免维护两份几乎相同的 UI。
 */
let fsTarget: 'form' | 'clone' = 'form'

async function openBrowse(path: string, target: 'form' | 'clone' = 'form', keepOpen = false) {
  fsTarget = target
  if (!keepOpen) fsDlg.value = true
  fsLoading.value = true
  fsMessage.value = ''
  try {
    const d = await browseDirs(path || '')
    fsPath.value = d.path
    fsParent.value = d.parent
    fsRoot.value = d.root
    fsDirs.value = d.dirs
    fsMessage.value = d.message ?? ''
    fsJump.value = d.path
  } catch (e) {
    // 输错路径时保持对话框开着并提示原因，不要把用户踢出去重来
    ElMessage.error((e as Error).message)
    fsMessage.value = (e as Error).message
  } finally {
    fsLoading.value = false
  }
}

function pickDir() {
  if (!fsPath.value) return
  if (fsTarget === 'clone') cloneForm.localPath = fsPath.value
  else form.localPath = fsPath.value
  fsDlg.value = false
}

// ---------------------------------------------------------------- 克隆

const cloneDlg = ref(false)
const cloning = ref(false)
const cloneDone = ref(false)
const cloneError = ref('')
const cloneLog = ref<string[]>([])
const cloneForm = reactive({ gitUrl: '', localPath: '', branch: '' })
/** 轮询定时器。离开页面或关闭对话框必须清掉，否则会一直打后端。 */
let cloneTimer: number | undefined

function openClone() {
  // 把主表单里已经填好的地址带过来 —— 用户通常先填了这个才想起要拉代码
  cloneForm.gitUrl = cloneForm.gitUrl || form.gitUrl || ''
  cloneForm.localPath = cloneForm.localPath || form.localPath || ''
  cloneForm.branch = cloneForm.branch || form.defaultBranch || 'main'
  cloneError.value = ''
  cloneLog.value = []
  cloneDone.value = false
  cloneDlg.value = true
}

async function startClone() {
  cloning.value = true
  cloneError.value = ''
  cloneLog.value = []
  cloneDone.value = false
  try {
    const { id } = await startProjectClone(cloneForm.gitUrl, cloneForm.localPath, cloneForm.branch)
    ElMessage.success('已开始克隆，进度见下方')
    pollClone(id)
  } catch (e) {
    cloneError.value = (e as Error).message
    cloning.value = false
  }
}

function pollClone(id: string) {
  clearCloneTimer()
  cloneTimer = window.setInterval(async () => {
    try {
      const s = await getProjectClone(id)
      cloneLog.value = s.log
      if (s.finished) {
        clearCloneTimer()
        cloning.value = false
        cloneDone.value = s.ok
        if (s.ok && s.status === 'SKIPPED') {
          // 本地已经有仓库，没拉也没动 —— 别报「克隆完成」，那会让人以为刚拉了一份新的
          ElMessage.warning('本地已有仓库，未做任何改动')
        } else if (s.ok) {
          ElMessage.success('克隆完成')
        } else {
          cloneError.value = s.error || '克隆失败'
        }
      }
    } catch (e) {
      // 任务查不到（后端重启）就别再轮询了，否则每秒报一次错
      clearCloneTimer()
      cloning.value = false
      cloneError.value = (e as Error).message
    }
  }, 1000)
}

function clearCloneTimer() {
  if (cloneTimer !== undefined) {
    window.clearInterval(cloneTimer)
    cloneTimer = undefined
  }
}

/** 克隆成功后把地址与路径一起填回主表单，用户接着补名字就能保存。 */
function applyClone() {
  form.gitUrl = cloneForm.gitUrl
  form.localPath = cloneForm.localPath
  form.defaultBranch = cloneForm.branch || form.defaultBranch
  cloneDlg.value = false
  ElMessage.success('已填入表单，补上项目编号和名称后保存')
}


const typeTags = computed(() => {
  const count: Record<string, number> = {}
  for (const p of projects.value) count[p.projectType] = (count[p.projectType] ?? 0) + 1
  return Object.entries(count).map(([label, c]) => ({ label, count: c }))
})

/** 项目卡左上角的方块字：取名字第一个字符，中文取首字、英文取首字母。 */
function initial(name: string): string {
  const s = (name || '').trim()
  if (!s) return '?'
  return s.slice(0, 1).toUpperCase()
}

function rateOf(p: ProjectView): number {
  if (!p.taskTotal) return 0
  return (p.taskSuccess / p.taskTotal) * 100
}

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

async function onMore(cmd: string, p: ProjectView) {
  if (cmd === 'delete') await onDelete(p)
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
  // 合并单独一档：它默认就是开的、只做快进、合不进时一个字都不改。
  // 把它和 push/deploy 一起标成「高危操作」，会让人以为打开它很危险，
  // 于是去关掉 —— 而关掉的真实后果是"任务改完了但代码永远进不了主分支"，
  // 那才是真正该避免的结果。
  if (key === 'allowMergeMain') {
    if (!value) return
    const where = form.defaultBranch
      ? `「${form.defaultBranch}」`
      : '（还没填默认分支，开了也合不了）'
    try {
      await ElMessageBox.confirm(
        `开启后，每个成功的任务都会把改动快进合并到本项目的默认分支 ${where}。`
          + '只做快进：目标分支上有别人的新提交时它会拒绝并留一句说明，'
          + '不会替你做合并提交，也不会动你未提交的改动。\n\n确认开启？',
        '开启自动合并',
        { type: 'info', confirmButtonText: '确认开启', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
    await applyPolicy(key, value)
    return
  }
  // 高危开关要二次确认：误开 allowPush 后果比误开别的都严重
  if (value && (key === 'allowPush' || key === 'allowDeploy')) {
    const what = 'Agent 可能在你没看过改动的情况下把代码推到远端/合并/部署。'
    try {
      await ElMessageBox.confirm(
        `开启「${policyLabels[key]}」后，${what}\n\n确认开启？`,
        '高危操作',
        { type: 'warning', confirmButtonText: '确认开启', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
  }
  await applyPolicy(key, value)
}

/** 落库并同步本地状态。从两个分支汇到一处，免得同一段代码抄两遍抄出差异。 */
async function applyPolicy(key: string, value: boolean) {
  try {
    await saveProjectConfig(editing.value!.id, {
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
  // allowMergeMain 不算高危：它默认开着、只做快进、合不进时一个字都不改。
  // 标成红色会让人以为打开它很危险，反而去关掉 —— 那才是真正的坏结果。
  return key === 'allowPush' || key === 'allowDeploy' ? 'is-high' : 'is-ok'
}
function riskHint(key: string) {
  if (key === 'allowPush') return '默认关闭：需求禁止未经确认自动 push'
  if (key === 'allowMergeMain') {
    // 说清"合并到哪里"：目标取下面填的默认分支，不是写死的 master/main
    return '默认开启：只做快进，合不进时不动任何文件；关掉后可在任务详情里手动点「现在合并」'
  }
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

// 离开页面时停掉克隆轮询：定时器没有随组件销毁自动清理，
// 不停的话用户切走之后它还在每秒打一次后端，直到刷新整页
onUnmounted(clearCloneTimer)
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 工具条 */
.bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.bar__left {
  display: flex;
  align-items: center;
  gap: 6px;
}
.bar__hint {
  margin-left: 6px;
  font-size: 11px;
  color: var(--ink-400);
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: var(--radius-full);
  border: 1px solid var(--border);
  background: var(--bg-surface);
  font-size: 11px;
  color: var(--ink-600);
}
.chip--static {
  pointer-events: none;
}
.n {
  font-weight: 600;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}

.note {
  margin: 0;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-600);
}
.note b {
  color: var(--ink-800);
}

/* ------------------------------------------------------------------ 网格 */
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(400px, 1fr));
  gap: var(--space-3);
  /* 各卡按自身内容定高：描述长短不一，拉齐会留下一大片空白 */
  align-items: start;
  min-height: 160px;
}

.card {
  display: flex;
  flex-direction: column;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4) var(--space-4);
  transition: border-color 0.12s;
}
.card:hover {
  border-color: var(--border-strong);
}

.card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-2);
}
.card__id {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
}
.card__mark {
  flex: 0 0 32px;
  height: 32px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-sm);
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
  color: var(--bg-surface);
  font-size: var(--text-xs);
  font-weight: 600;
}
.card__names {
  min-width: 0;
}
.card__name {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
  line-height: 1.3;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.card__no {
  display: flex;
  align-items: center;
  gap: 5px;
  margin-top: 3px;
  min-width: 0;
  white-space: nowrap;
}
.card__no .mono {
  overflow: hidden;
  text-overflow: ellipsis;
}
.card__act {
  display: flex;
  align-items: center;
  gap: 0;
  flex: 0 0 auto;
}
.more {
  padding: 4px 6px;
}

.card__desc {
  margin: var(--space-2) 0 var(--space-3);
  font-size: 11px;
  line-height: 1.7;
  color: var(--ink-500);
  /* 描述是补充信息，不该把卡片撑得比配置项还高；三行足够判断这是什么项目 */
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: 18px;
}

.kv {
  margin: 0 0 var(--space-2);
  display: grid;
  grid-template-columns: 40px minmax(0, 1fr);
  row-gap: 5px;
  column-gap: var(--space-2);
  font-size: 11px;
}
.kv dt {
  color: var(--ink-400);
}
.kv dd {
  margin: 0;
  min-width: 0;
  color: var(--ink-800);
}
.kv__env {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.kv code {
  padding: 0 5px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-600);
}
.kv code.path,
.kv code.cmd {
  word-break: break-all;
}

/* ------------------------------------------------------------------ 负责人 */
.owner {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  padding-top: var(--space-2);
  border-top: 1px dashed var(--border);
}
.owner__lb {
  font-size: 11px;
  color: var(--ink-400);
}
.owner__hint {
  font-size: 10px;
  color: var(--ink-400);
  line-height: 1.5;
}

/* ------------------------------------------------------------------ 任务量 */
.done {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-2);
}
.done__lb {
  font-size: 11px;
  color: var(--ink-400);
}
.done__v {
  font-size: var(--text-xs);
  font-weight: 650;
  color: var(--ink-800);
  font-variant-numeric: tabular-nums;
}
.done__v i {
  font-style: normal;
  font-weight: 400;
  font-size: 10px;
  color: var(--ink-400);
}
.done__track {
  flex: 1 1 auto;
  min-width: 40px;
  height: 4px;
  border-radius: 2px;
  background: var(--ink-100);
  overflow: hidden;
}
.done__fill {
  height: 100%;
  border-radius: 2px;
  background: var(--success);
  transition: width 0.3s;
}
.done__fill.is-zero {
  background: transparent;
}
.done__pct {
  flex: 0 0 34px;
  text-align: right;
  font-size: 10px;
  color: var(--ink-500);
  font-variant-numeric: tabular-nums;
}
.done__pct.is-zero {
  color: var(--ink-300);
}

/* ------------------------------------------------------------------ 探查 */
.probe {
  margin-top: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  font-size: 10px;
  line-height: 1.7;
}
.probe__row {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.probe__i::before {
  content: '';
  display: inline-block;
  width: 5px;
  height: 5px;
  margin-right: 4px;
  border-radius: 50%;
  background: currentColor;
  vertical-align: 1px;
}
.probe__i.is-ok {
  color: var(--success-dark);
}
.probe__i.is-warn {
  color: var(--warning-dark);
}
.probe__i.is-bad {
  color: var(--danger-dark);
}
.probe__sub {
  margin-top: 4px;
  color: var(--ink-600);
}
.probe__msg {
  margin-top: 4px;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 空态 */
.blank {
  grid-column: 1 / -1;
  padding: var(--space-10) var(--space-4);
  text-align: center;
}
.blank__mark {
  width: 44px;
  height: 44px;
  margin: 0 auto var(--space-3);
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius);
  background: var(--brand-50);
  color: var(--brand-500);
  font-size: 20px;
}
.blank__t {
  margin: 0 0 4px;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-800);
}
.blank__d {
  margin: 0 auto var(--space-3);
  max-width: 420px;
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 弹窗 */
.tip {
  color: var(--ink-400);
  font-size: 11px;
  line-height: 1.7;
}
.tip code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
}
.tip--block {
  margin-top: var(--space-2);
}
.dlg-sub {
  margin: var(--space-4) 0 var(--space-3);
  padding-bottom: 6px;
  border-bottom: 1px dashed var(--border);
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-700);
}

.policy {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.policy__row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.policy__name {
  font-size: var(--text-xs);
  color: var(--ink-800);
}
.policy__risk {
  margin-left: auto;
  font-size: 10px;
}
.risk-high,
.is-high {
  color: var(--warning-dark);
}
.risk-ok,
.is-ok {
  color: var(--ink-400);
}

.wt-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.wt-head__t {
  font-size: 11px;
  line-height: 1.7;
  color: var(--ink-500);
}
.wt-new {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
  padding-top: var(--space-3);
  border-top: 1px dashed var(--border);
}
.wt-new__hint {
  font-size: 10px;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 小件 */
.pill {
  display: inline-block;
  font-size: 10px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-500);
  white-space: nowrap;
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}
.mono {
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-500);
}
.path {
  font-family: var(--font-mono);
  font-size: 10px;
  word-break: break-all;
}
.dash {
  color: var(--ink-300);
  font-size: 11px;
}
.danger-text {
  color: var(--danger-dark);
}

@media (max-width: 900px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* ---------------------------------------------------------- 目录选择器 */
.fs-bar {
  display: flex;
  gap: 8px;
  align-items: center;
}
.fs-bar__now {
  font-family: var(--font-mono, monospace);
  font-size: 11px;
  opacity: 0.7;
}
.fs-path {
  margin: 10px 0 6px;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--el-text-color-regular);
  word-break: break-all;
}
.fs-list {
  height: 300px;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
}
.fs-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 12px;
  cursor: pointer;
  border-bottom: 1px solid var(--el-border-color-extra-light);
}
.fs-item:hover {
  background: var(--el-fill-color-light);
}
.fs-item__name {
  flex: 1;
  font-family: var(--font-mono, monospace);
  font-size: 13px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fs-item__git {
  font-size: 11px;
  padding: 0 6px;
  border-radius: 3px;
  color: var(--el-color-success);
  background: var(--el-color-success-light-9);
}
.fs-item__go {
  font-size: 11px;
  color: var(--el-text-color-placeholder);
}
.fs-msg {
  padding: 24px 12px;
  text-align: center;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}

/* ------------------------------------------------------------ 克隆进度 */
.clone-log {
  max-height: 220px;
  overflow: auto;
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-family: var(--font-mono, monospace);
  font-size: 11px;
  line-height: 1.6;
  /* git 的进度行带 ANSI 色彩码，这里不做解析，靠滚动看最后几行就够 */
  white-space: pre-wrap;
  word-break: break-all;
}
.clone-log__line {
  color: var(--el-text-color-regular);
}
.clone-err {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
  font-size: 12px;
  white-space: pre-wrap;
}
</style>
