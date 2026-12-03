<template>
  <div>
    <!-- 顶部：一句需求就能建任务。省掉一切可省的字段。 -->
    <el-card shadow="never" class="new-card">
      <div class="new-head">
        <b>新建任务</b>
        <span class="hint">用一句话说清要什么，其余交给调度器</span>
      </div>
      <el-input
        v-model="form.requirement"
        type="textarea"
        :rows="2"
        resize="none"
        placeholder="例如：给 MathUtil 增加一个静态方法 multiply(int a,int b)，返回 a*b"
        @keydown.ctrl.enter="onCreate"
      />
      <div class="new-actions">
        <el-select
          v-model="form.preferredAgentKey"
          clearable
          placeholder="不指定 Agent"
          class="new-actions__agent"
        >
          <el-option v-for="a in dispatchable" :key="a.agentKey" :label="a.displayName" :value="a.agentKey" />
        </el-select>
        <el-input v-model="form.cwd" placeholder="工作目录（留空用默认）" class="new-actions__cwd" />
        <el-button
          type="primary"
          :loading="creating"
          :disabled="!form.requirement.trim()"
          @click="onCreate"
        >
          创建任务
        </el-button>
        <span class="hint">Ctrl + Enter 提交</span>
      </div>
    </el-card>

    <!-- 状态筛选：一行 tab，不带二级筛选器 -->
    <el-card shadow="never" class="list-card">
      <template #header>
        <div class="list-head">
          <div class="tabs">
            <button
              v-for="t in tabs"
              :key="t.key"
              class="tab"
              :class="{ 'is-active': filter === t.key }"
              @click="setFilter(t.key)"
            >
              {{ t.label }}
              <em v-if="countOf(t.key)">{{ countOf(t.key) }}</em>
            </button>
          </div>
          <div class="head-right">
            <span class="dispatcher" :class="{ 'is-off': !dispatcher.enabled }">
              <i class="dispatcher__dot" />
              调度器 {{ dispatcher.enabled ? '运行中' : '已停用' }}
              <template v-if="dispatcher.inFlight">· 执行 {{ dispatcher.inFlight }}</template>
            </span>
            <el-button text size="small" :loading="loading" @click="load">刷新</el-button>
          </div>
        </div>
      </template>

      <el-table
        :data="tasks"
        v-loading="loading"
        size="small"
        row-key="taskNo"
        @row-click="openDetail"
      >
        <el-table-column prop="taskNo" label="编号" width="112">
          <template #default="{ row }">
            <span class="mono">{{ row.taskNo }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="title" label="任务" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="title-cell">{{ row.title }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="96">
          <template #default="{ row }">
            <span class="muted">{{ row.taskTypeLabel }}</span>
          </template>
        </el-table-column>
        <el-table-column label="复杂度" width="82">
          <template #default="{ row }">
            <el-tag
              size="small"
              effect="light"
              :type="
                row.complexity === 'COMPLEX' ? 'danger' : row.complexity === 'MEDIUM' ? 'warning' : 'info'
              "
            >
              {{ row.complexityLabel }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag size="small" effect="light" :type="statusTagType(row.status)">
              {{ row.statusLabel }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="执行 Agent" width="132">
          <template #default="{ row }">
            <span class="muted">{{ agentName(row.primaryAgentId) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="146">
          <template #default="{ row }">
            <span class="muted time">{{ fmtTime(row.createdAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="128" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click.stop="openDetail(row)">详情</el-button>
            <!--
              以前一行的 5 个动作按钮全部平铺，宽屏下能占满 190px，
              窄屏直接换行把表格撑高。主操作「详情」留在外面，
              其余收进下拉 —— 同一时刻最多只有 2 个动作是有效的。
            -->
            <el-dropdown trigger="click" @command="(c: string) => onCommand(c, row)">
              <el-button link size="small" class="more-btn" @click.stop>
                更多
                <el-icon><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="isActive(row.status)" command="pause">暂停</el-dropdown-item>
                  <el-dropdown-item v-if="row.status === 'PAUSED'" command="resume">恢复</el-dropdown-item>
                  <el-dropdown-item
                    v-if="row.status === 'FAILED' || row.status === 'CANCELLED'"
                    command="retry"
                  >
                    重试
                  </el-dropdown-item>
                  <el-dropdown-item
                    v-if="isActive(row.status) || row.status === 'PAUSED'"
                    command="cancel"
                    divided
                  >
                    <span class="danger-text">取消任务</span>
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
        <template #empty>
          <div class="blank">
            <div class="blank__mark">·</div>
            <div class="blank__title">{{ filter === '' ? '还没有任务' : '这个状态下没有任务' }}</div>
            <div class="blank__desc">
              {{ filter === ''
                ? `在微信里跟${auth.aiLabel}说一句要做什么，或者去「执行台」直接跑一个 Agent。`
                : '换个状态看看，或者去「全部」看所有任务。' }}
            </div>
          </div>
        </template>
      </el-table>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown } from '@element-plus/icons-vue'
import {
  cancelTask,
  createTask,
  isActive,
  listTasks,
  pauseTask,
  resumeTask,
  retryTask,
  statusTagType,
  type DispatcherState,
  type TaskSummary,
  type TaskView
} from '@/api/task'
import { listAgents, type AgentView } from '@/api/agent'
import { useAuthStore } from '@/stores/auth'
import { fmtTime } from '@/utils/time'

const router = useRouter()
// 空态文案里要提"跟谁说话"，名字得跟着当前账号走（见 aiLabel）。
const auth = useAuthStore()

const tasks = ref<TaskView[]>([])
const loading = ref(false)
const creating = ref(false)
const filter = ref('')
const agents = ref<AgentView[]>([])
const summary = ref<TaskSummary>({ total: 0, today: 0, running: 0, byStatus: {} })
const dispatcher = ref<DispatcherState>({ enabled: false, pollIntervalMs: 0, stepTimeoutMs: 0, inFlight: 0 })

const form = reactive({ requirement: '', cwd: '', preferredAgentKey: '' })

const tabs = [
  { key: '', label: '全部' },
  { key: 'QUEUED', label: '排队' },
  { key: 'RUNNING', label: '执行中' },
  { key: 'VERIFYING', label: '验收' },
  { key: 'SUCCESS', label: '成功' },
  { key: 'FAILED', label: '失败' },
  { key: 'PAUSED', label: '暂停' }
]

const dispatchable = computed(() => agents.value.filter((a) => a.dispatchable))

function countOf(key: string): number {
  if (!key) return summary.value.total
  return summary.value.byStatus[key] ?? 0
}

function agentName(id?: number | null): string {
  if (!id) return '—'
  const a = agents.value.find((x) => x.id === id)
  return a ? a.displayName : `#${id}`
}

// 时间格式化统一走 @/utils/time —— 之前每个页面各写一份，口径还不一致
// （有的截 19 位、有的截 16 位），同一个界面上看着像两个系统。

async function load() {
  loading.value = true
  try {
    const r = await listTasks(filter.value || undefined)
    tasks.value = r.items
    summary.value = r.summary
    dispatcher.value = r.dispatcher
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function loadAgents() {
  try {
    const r = await listAgents()
    agents.value = r.items
  } catch {
    // Agent 列表拿不到不影响任务列表本身，只是下拉里没得选
  }
}

function setFilter(k: string) {
  filter.value = k
  load()
}

function openDetail(row: TaskView) {
  router.push(`/tasks/${row.taskNo}`)
}

/** 下拉命令分发。放一个函数里做，比在模板里挂四个 handler 干净。 */
function onCommand(cmd: string, row: TaskView) {
  if (cmd === 'pause') onPause(row)
  else if (cmd === 'resume') onResume(row)
  else if (cmd === 'retry') onRetry(row)
  else if (cmd === 'cancel') onCancel(row)
}

async function onCreate() {
  const req = form.requirement.trim()
  if (!req) return
  creating.value = true
  try {
    const detail = await createTask({
      requirement: req,
      preferredAgentKey: form.preferredAgentKey || undefined,
      cwd: form.cwd.trim() || undefined
    })
    form.requirement = ''
    ElMessage.success(`已创建 ${detail.taskNo}`)
    await load()
    router.push(`/tasks/${detail.taskNo}`)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '创建失败')
  } finally {
    creating.value = false
  }
}

async function onCancel(row: TaskView) {
  try {
    await ElMessageBox.confirm(`确认取消 ${row.taskNo}？正在执行的 Agent 会被中断。`, '取消任务', {
      type: 'warning'
    })
  } catch {
    return
  }
  try {
    await cancelTask(row.taskNo)
    ElMessage.success('已取消')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '取消失败')
  }
}

async function onPause(row: TaskView) {
  try {
    await pauseTask(row.taskNo)
    ElMessage.success('已暂停')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '暂停失败')
  }
}

async function onResume(row: TaskView) {
  try {
    await resumeTask(row.taskNo)
    ElMessage.success('已恢复')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '恢复失败')
  }
}

async function onRetry(row: TaskView) {
  try {
    await retryTask(row.taskNo)
    ElMessage.success('已重新入队，只重做失败的步骤')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '重试失败')
  }
}

// 有任务在跑时才自动刷新：全都收尾了就停下来，避免无意义的轮询
let timer: number | undefined
function scheduleRefresh() {
  timer = window.setInterval(() => {
    if (tasks.value.some((t) => isActive(t.status))) load()
  }, 5000)
}

onMounted(() => {
  load()
  loadAgents()
  scheduleRefresh()
})

onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
})
</script>

<style scoped>
.new-card {
  margin-bottom: var(--space-4);
}
.new-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.new-head b {
  font-size: var(--text-md);
  color: var(--ink-900);
}
.new-actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
  flex-wrap: wrap;
}
.new-actions__agent {
  width: 176px;
}
.new-actions__cwd {
  width: 300px;
}
@media (max-width: 860px) {
  .new-actions__agent,
  .new-actions__cwd {
    width: 100%;
  }
}

.hint {
  color: var(--ink-400);
  font-size: var(--text-xs);
}

.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}

/* 筛选 tab：用真实的 button 而不是 span，键盘可聚焦 */
.tabs {
  display: flex;
  gap: 2px;
  flex-wrap: wrap;
}
.tab {
  border: none;
  background: transparent;
  padding: 5px 11px;
  border-radius: var(--radius-full);
  font-size: var(--text-sm);
  color: var(--ink-600);
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease;
  font-family: inherit;
}
.tab:hover {
  background: var(--bg-hover);
}
.tab.is-active {
  background: var(--brand-50);
  color: var(--brand-600);
  font-weight: 600;
}
.tab em {
  font-style: normal;
  margin-left: 5px;
  color: var(--ink-400);
  font-size: var(--text-xs);
  font-variant-numeric: tabular-nums;
}
.tab.is-active em {
  color: var(--brand-500);
}

.head-right {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.dispatcher {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: var(--text-xs);
  color: var(--success-dark);
  background: var(--success-bg);
  padding: 3px 9px;
  border-radius: var(--radius-full);
}
.dispatcher__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--success);
}
.dispatcher.is-off {
  color: var(--ink-500);
  background: var(--ink-100);
}
.dispatcher.is-off .dispatcher__dot {
  background: var(--ink-400);
}

.muted {
  color: var(--ink-500);
  font-size: var(--text-sm);
}
.title-cell {
  color: var(--ink-800);
}
.time {
  font-variant-numeric: tabular-nums;
}
.danger-text {
  color: var(--danger);
}
.more-btn {
  margin-left: 2px;
}
.more-btn :deep(.el-icon) {
  margin-left: 2px;
  font-size: 12px;
}

:deep(.el-table__row) {
  cursor: pointer;
}

/* ------------------------------------------------------------------ 空状态 */
.blank {
  padding: var(--space-10) var(--space-4);
  text-align: center;
}
.blank__mark {
  width: 40px;
  height: 40px;
  margin: 0 auto var(--space-3);
  border-radius: var(--radius-full);
  background: var(--ink-100);
  color: var(--ink-400);
  font-size: 20px;
  line-height: 40px;
}
.blank__title {
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.blank__desc {
  margin-top: 4px;
  font-size: var(--text-sm);
  color: var(--ink-500);
}
</style>
