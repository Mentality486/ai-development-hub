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
        placeholder="例如：给 MathUtil 增加一个静态方法 multiply(int a,int b)，返回 a*b"
        @keydown.ctrl.enter="onCreate"
      />
      <div class="new-actions">
        <el-select v-model="form.preferredAgentKey" clearable placeholder="不指定 Agent" style="width: 180px">
          <el-option v-for="a in dispatchable" :key="a.agentKey" :label="a.displayName" :value="a.agentKey" />
        </el-select>
        <el-input v-model="form.cwd" placeholder="工作目录（留空用默认）" style="width: 320px" />
        <el-button type="primary" :loading="creating" :disabled="!form.requirement.trim()" @click="onCreate">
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
            <span
              v-for="t in tabs"
              :key="t.key"
              class="tab"
              :class="{ active: filter === t.key }"
              @click="setFilter(t.key)"
            >
              {{ t.label }}<em v-if="countOf(t.key)">{{ countOf(t.key) }}</em>
            </span>
          </div>
          <div class="head-right">
            <span class="dispatcher" :class="{ off: !dispatcher.enabled }">
              调度器 {{ dispatcher.enabled ? '运行中' : '已停用' }}
              <template v-if="dispatcher.inFlight">· 执行 {{ dispatcher.inFlight }}</template>
            </span>
            <el-button text size="small" :loading="loading" @click="load">刷新</el-button>
          </div>
        </div>
      </template>

      <el-table :data="tasks" v-loading="loading" size="small" empty-text="还没有任务" @row-click="openDetail">
        <el-table-column prop="taskNo" label="编号" width="110">
          <template #default="{ row }"><code>{{ row.taskNo }}</code></template>
        </el-table-column>
        <el-table-column prop="title" label="任务" min-width="260" show-overflow-tooltip />
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <span class="muted">{{ row.taskTypeLabel }}</span>
          </template>
        </el-table-column>
        <el-table-column label="复杂度" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.complexity === 'COMPLEX' ? 'danger' : row.complexity === 'MEDIUM' ? 'warning' : 'info'">
              {{ row.complexityLabel }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag size="small" :type="statusTagType(row.status)">{{ row.statusLabel }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="执行 Agent" width="140">
          <template #default="{ row }">
            <span class="muted">{{ agentName(row.primaryAgentId) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="150">
          <template #default="{ row }">
            <span class="muted">{{ fmtTime(row.createdAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="190" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click.stop="openDetail(row)">详情</el-button>
            <el-button
              v-if="isActive(row.status)"
              link
              type="warning"
              size="small"
              @click.stop="onPause(row)"
            >暂停</el-button>
            <el-button
              v-if="row.status === 'PAUSED'"
              link
              type="primary"
              size="small"
              @click.stop="onResume(row)"
            >恢复</el-button>
            <el-button
              v-if="isActive(row.status) || row.status === 'PAUSED'"
              link
              type="danger"
              size="small"
              @click.stop="onCancel(row)"
            >取消</el-button>
            <el-button
              v-if="row.status === 'FAILED' || row.status === 'CANCELLED'"
              link
              type="primary"
              size="small"
              @click.stop="onRetry(row)"
            >重试</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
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

const router = useRouter()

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

function fmtTime(t?: string | null): string {
  if (!t) return '—'
  return t.replace('T', ' ').substring(0, 19)
}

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
  margin-bottom: 16px;
}
.new-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-bottom: 10px;
}
.new-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 10px;
  flex-wrap: wrap;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.tabs {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.tab {
  padding: 4px 12px;
  border-radius: 14px;
  font-size: 13px;
  color: #606266;
  cursor: pointer;
}
.tab:hover {
  background: #f5f7fa;
}
.tab.active {
  background: #ecf5ff;
  color: #409eff;
  font-weight: 600;
}
.tab em {
  font-style: normal;
  margin-left: 4px;
  color: #a8abb2;
  font-size: 12px;
}
.head-right {
  display: flex;
  align-items: center;
  gap: 10px;
}
.dispatcher {
  font-size: 12px;
  color: #67c23a;
}
.dispatcher.off {
  color: #f56c6c;
}
.muted {
  color: #909399;
  font-size: 12px;
}
:deep(.el-table__row) {
  cursor: pointer;
}
</style>
