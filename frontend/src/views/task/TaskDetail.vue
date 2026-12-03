<template>
  <div v-loading="loading">
    <!-- 头部：编号、状态、一句话标题、右侧动作。看完这一行就知道这任务什么情况 -->
    <el-card shadow="never" class="head-card">
      <div class="head">
        <div class="head-left">
          <div class="head-line1">
            <code class="task-no">{{ task?.taskNo }}</code>
            <el-tag :type="statusTagType(task?.status || '')" size="small">{{ task?.statusLabel }}</el-tag>
            <el-tag size="small" type="info">{{ task?.taskTypeLabel }}</el-tag>
            <el-tag
              size="small"
              :type="task?.complexity === 'COMPLEX' ? 'danger' : task?.complexity === 'MEDIUM' ? 'warning' : 'info'"
            >{{ task?.complexityLabel }}</el-tag>
          </div>
          <div class="task-title">{{ task?.title }}</div>
        </div>
        <div class="head-right">
          <el-button v-if="task && isActive(task.status)" type="warning" plain size="small" @click="onPause">暂停</el-button>
          <el-button v-if="task?.status === 'PAUSED'" type="primary" plain size="small" @click="onResume">恢复</el-button>
          <el-button v-if="task && (isActive(task.status) || task.status === 'PAUSED')" type="danger" plain size="small" @click="onCancel">取消</el-button>
          <el-button v-if="task && (task.status === 'FAILED' || task.status === 'CANCELLED')" type="primary" size="small" @click="onRetry">重试</el-button>
          <el-button text size="small" @click="$router.push('/tasks')">返回列表</el-button>
        </div>
      </div>
    </el-card>

    <el-row :gutter="16" style="margin-top: 16px">
      <el-col :xs="24" :sm="24" :md="16" :lg="16">
        <!-- 用户原话：一字不改地展示，这是判断"AI 有没有跑偏"的基准 -->
        <el-card shadow="never" class="block">
          <template #header><b>用户原始需求</b></template>
          <div class="quote">{{ task?.rawRequirement }}</div>
        </el-card>

        <!-- 调度决策：需求强制要记录"为什么选它"，所以放在显眼位置 -->
        <el-card shadow="never" class="block">
          <template #header>
            <div class="block-head">
              <b>调度决策</b>
              <span class="hint">为什么选这个 Agent、为什么没选别的</span>
            </div>
          </template>
          <pre class="reason">{{ task?.dispatchReason || '（无）' }}</pre>
          <el-divider v-if="task?.analysisSummary" />
          <div v-if="task?.analysisSummary" class="analysis">
            <span class="lbl">分析：</span>{{ task.analysisSummary }}
          </div>
        </el-card>

        <!-- 步骤：带依赖关系，一眼看出哪一步在等哪一步 -->
        <el-card shadow="never" class="block">
          <template #header><b>执行步骤</b></template>
          <el-table :data="task?.steps || []" size="small" empty-text="还没有拆解步骤">
            <el-table-column label="序" prop="seq" width="50" />
            <el-table-column label="步骤" min-width="150">
              <template #default="{ row }">
                {{ row.title }}
                <span v-if="row.dependsOn" class="dep">依赖 #{{ row.dependsOn }}</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="stepTag(row.status)">{{ stepLabel(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="执行记录" width="110">
              <template #default="{ row }">
                <router-link v-if="row.runId" :to="`/agents/console?run=${runNoOf(row.runId)}`" class="link">
                  查看
                </router-link>
                <span v-else class="muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="结论" min-width="220" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="muted">{{ row.outputSummary || row.errorMessage || '—' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 验收结果：编译/测试/AI 自己的结论 -->
        <el-card shadow="never" class="block">
          <template #header>
            <div class="block-head">
              <b>验收结果</b>
              <span class="hint">Agent 说完成不等于完成</span>
            </div>
          </template>
          <div class="gates">
            <div class="gate">
              <span class="gl">编译</span>
              <el-tag size="small" :type="gateType(task?.buildResult)">{{ gateLabel(task?.buildResult) }}</el-tag>
            </div>
            <div class="gate">
              <span class="gl">测试</span>
              <el-tag size="small" :type="gateType(task?.testResult)">{{ gateLabel(task?.testResult) }}</el-tag>
            </div>
            <div class="gate">
              <span class="gl">改动</span>
              <span>{{ task?.diffStat || '—' }}</span>
            </div>
          </div>
          <el-alert v-if="task?.buildResult === 'SKIPPED'" type="info" :closable="false" show-icon style="margin-top: 12px">
            这个目录不是 Maven 项目，所以编译与测试没有执行（如实记 SKIPPED，不假装通过）。
          </el-alert>
          <el-alert v-if="task?.errorMessage" type="error" :closable="false" show-icon style="margin-top: 12px">
            {{ task.errorMessage }}
          </el-alert>
          <template v-if="task?.resultSummary">
            <el-divider />
            <pre class="summary">{{ task.resultSummary }}</pre>
          </template>
        </el-card>

        <!-- 日志给整栏宽度。
             为什么不放在右栏（踩过）：先放在 390px 宽的右栏里，时间戳占 132px、
             类型占 62px，剩不到 200px，一行日志只显示两三个字就折行，
             实际上等于不可读。日志是判断"任务到底怎么跑的"主要依据，必须给足宽度。 -->
        <el-card shadow="never" class="block">
          <template #header>
            <div class="block-head">
              <b>任务日志</b>
              <span class="hint">共 {{ task?.logs?.length || 0 }} 条</span>
              <el-button text size="small" style="margin-left: auto" @click="load">刷新</el-button>
            </div>
          </template>
          <div class="logbox">
            <div v-if="!task?.logs?.length" class="empty">还没有日志</div>
            <div v-for="l in task?.logs || []" :key="l.id" class="logline" :class="'lv-' + l.level.toLowerCase()">
              <span class="lt">{{ fmtTimeShort(l.time) }}</span>
              <span class="lk">{{ l.type }}</span>
              <span class="lc">{{ l.content }}</span>
            </div>
          </div>
        </el-card>
      </el-col>

      <el-col :xs="24" :sm="24" :md="8" :lg="8">
        <el-card shadow="never" class="block">
          <template #header><b>任务信息</b></template>
          <el-descriptions :column="1" size="small" border>
            <el-descriptions-item label="负责人">
              {{ primaryAgent ? `${primaryAgent.displayName}（${primaryAgent.agentKey}）` : '—' }}
            </el-descriptions-item>
            <el-descriptions-item label="复核 Agent">
              {{ reviewerAgent ? reviewerAgent.displayName : '无需复核' }}
            </el-descriptions-item>
            <el-descriptions-item label="工作目录">
              <code class="path">{{ task?.worktreePath || '—' }}</code>
            </el-descriptions-item>
            <el-descriptions-item label="分支">
              <code class="path">{{ task?.branchName || '—' }}</code>
            </el-descriptions-item>
            <el-descriptions-item label="创建">{{ fmtTime(task?.createdAt) }}</el-descriptions-item>
            <el-descriptions-item label="开始">{{ fmtTime(task?.startedAt) }}</el-descriptions-item>
            <el-descriptions-item label="结束">{{ fmtTime(task?.finishedAt) }}</el-descriptions-item>
            <el-descriptions-item label="重试">{{ task?.retryCount }} / {{ task?.maxRetry }}</el-descriptions-item>
          </el-descriptions>
        </el-card>

        <el-card shadow="never" class="block">
          <template #header><b>参战 Agent</b></template>
          <div v-if="!task?.agents?.length" class="empty">还没有分配</div>
          <div v-for="a in task?.agents || []" :key="a.id" class="agent-row">
            <div class="ar-line">
              <span class="ar-name">{{ agentName(a.agentId) }}</span>
              <el-tag size="small" :type="a.role === 'PRIMARY' ? 'primary' : 'info'">
                {{ a.role === 'PRIMARY' ? '主执行' : a.role === 'REVIEWER' ? '复核' : '协助' }}
              </el-tag>
              <el-tag size="small" :type="agentStatusTag(a.status)">{{ agentStatusLabel(a.status) }}</el-tag>
              <span class="ar-score">{{ a.score }} 分</span>
            </div>
            <div v-if="a.scoreDetail" class="ar-detail">{{ a.scoreDetail }}</div>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  cancelTask,
  getTask,
  isActive,
  pauseTask,
  resumeTask,
  retryTask,
  statusTagType,
  type TaskDetailView
} from '@/api/task'
import { listAgents, type AgentView } from '@/api/agent'

const route = useRoute()
const router = useRouter()

const task = ref<TaskDetailView | null>(null)
const agents = ref<AgentView[]>([])
const loading = ref(false)

const primaryAgent = computed(() => {
  const a = task.value?.agents?.find((x) => x.role === 'PRIMARY')
  return a ? agents.value.find((x) => x.id === a.agentId) : undefined
})
const reviewerAgent = computed(() => {
  const a = task.value?.agents?.find((x) => x.role === 'REVIEWER')
  return a ? agents.value.find((x) => x.id === a.agentId) : undefined
})

function agentName(id: number): string {
  const a = agents.value.find((x) => x.id === id)
  return a ? a.displayName : `#${id}`
}

function fmtTime(t?: string | null): string {
  if (!t) return '—'
  return t.replace('T', ' ').substring(0, 19)
}

/** 日志行左侧只显示时分秒：完整日期在任务信息里已有，这里省下的宽度给正文。 */
function fmtTimeShort(t?: string | null): string {
  if (!t) return ''
  const s = t.replace('T', ' ')
  return s.length > 11 ? s.substring(11, 19) : s
}

function stepLabel(s: string): string {
  return ({ PENDING: '未开始', RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败', SKIPPED: '跳过' } as Record<string, string>)[s] || s
}

function stepTag(s: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  if (s === 'SUCCESS') return 'success'
  if (s === 'FAILED') return 'danger'
  if (s === 'RUNNING') return 'primary'
  return 'info'
}

function agentStatusLabel(s: string): string {
  return ({ ASSIGNED: '已分配', RUNNING: '执行中', DONE: '已完成', FAILED: '失败' } as Record<string, string>)[s] || s
}

function agentStatusTag(s: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  if (s === 'DONE') return 'success'
  if (s === 'FAILED') return 'danger'
  if (s === 'RUNNING') return 'primary'
  return 'info'
}

function gateLabel(v?: string | null): string {
  if (!v) return '待执行'
  return ({ SUCCESS: '通过', FAILED: '未通过', SKIPPED: '未执行' } as Record<string, string>)[v] || v
}

function gateType(v?: string | null): 'success' | 'danger' | 'info' | 'warning' {
  if (v === 'SUCCESS') return 'success'
  if (v === 'FAILED') return 'danger'
  return 'info'
}

/** runId 是自增主键，runNo 是 RUN-10000+id，这里换算成可点的链接。 */
function runNoOf(runId: number): string {
  return `RUN-${10000 + runId}`
}

async function load() {
  loading.value = true
  try {
    task.value = await getTask(route.params.taskNo as string)
    if (!agents.value.length) {
      const r = await listAgents()
      agents.value = r.items
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function onCancel() {
  if (!task.value) return
  try {
    await ElMessageBox.confirm('确认取消？正在执行的 Agent 会被中断。', '取消任务', { type: 'warning' })
  } catch {
    return
  }
  try {
    await cancelTask(task.value.taskNo)
    ElMessage.success('已取消')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '取消失败')
  }
}

async function onPause() {
  if (!task.value) return
  try {
    await pauseTask(task.value.taskNo)
    ElMessage.success('已暂停')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '暂停失败')
  }
}

async function onResume() {
  if (!task.value) return
  try {
    await resumeTask(task.value.taskNo)
    ElMessage.success('已恢复')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '恢复失败')
  }
}

async function onRetry() {
  if (!task.value) return
  try {
    await retryTask(task.value.taskNo)
    ElMessage.success('已重新入队')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '重试失败')
  }
}

let timer: number | undefined
onMounted(() => {
  load()
  // 任务在推进中就自动跟着刷，收尾后停
  timer = window.setInterval(() => {
    if (task.value && isActive(task.value.status)) load()
  }, 5000)
})

onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
})
</script>

<style scoped>
.head-card :deep(.el-card__body) {
  padding: 14px 18px;
}
.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.head-line1 {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}
.task-no {
  font-size: 15px;
  font-weight: 600;
  color: var(--ink-900);
}
.task-title {
  font-size: 13px;
  color: var(--ink-600);
}
.head-right {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
.block {
  margin-bottom: 16px;
}
.block-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
}
.hint {
  color: var(--ink-500);
  font-size: 12px;
}
.quote {
  background: var(--bg-subtle);
  border-left: 3px solid var(--brand-500);
  padding: 10px 14px;
  border-radius: 4px;
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.reason {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.75;
  color: var(--ink-900);
  white-space: pre-wrap;
  word-break: break-word;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  background: var(--bg-subtle);
  padding: 10px 12px;
  border-radius: 4px;
}
.analysis {
  font-size: 13px;
  color: var(--ink-600);
}
.lbl {
  color: var(--ink-500);
}
.dep {
  margin-left: 6px;
  font-size: 11px;
  color: var(--warning);
}
.gates {
  display: flex;
  gap: 28px;
  flex-wrap: wrap;
}
.gate {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.gl {
  color: var(--ink-500);
}
.summary {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.8;
  color: var(--ink-900);
  white-space: pre-wrap;
  word-break: break-word;
}
.path {
  font-size: 11.5px;
  word-break: break-all;
}
.agent-row {
  padding: 8px 0;
  border-bottom: 1px dashed var(--border);
}
.agent-row:last-child {
  border-bottom: none;
}
.ar-line {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ar-name {
  font-size: 13px;
  font-weight: 500;
}
.ar-score {
  margin-left: auto;
  font-size: 12px;
  color: var(--brand-500);
}
.ar-detail {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--ink-500);
  line-height: 1.6;
  word-break: break-word;
}
.logbox {
  max-height: 480px;
  overflow: auto;
  background: #1e1e1e;
  border-radius: 4px;
  padding: 10px 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.empty {
  color: var(--ink-400);
  font-size: 13px;
  padding: 16px 0;
  text-align: center;
}
.logline {
  display: flex;
  gap: 10px;
  font-size: 12px;
  line-height: 1.75;
  color: #d4d4d4;
}
.lt {
  color: #6a9955;
  flex: 0 0 62px;
}
.lk {
  color: #569cd6;
  flex: 0 0 74px;
}
.lc {
  white-space: pre-wrap;
  word-break: break-all;
}
.lv-error .lc {
  color: #f48771;
}
.lv-warn .lc {
  color: #dcdcaa;
}
.link {
  color: var(--brand-500);
  font-size: 12px;
}
.muted {
  color: var(--ink-500);
  font-size: 12px;
}
</style>
