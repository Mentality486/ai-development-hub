<template>
  <div>
    <!-- 上方：选 Agent、写目录、写指令，一个按钮发起。四个动作，没有第五个。 -->
    <el-card shadow="never" class="exec-card">
      <el-form :inline="false" label-position="top">
        <el-row :gutter="16">
          <el-col :xs="24" :sm="24" :md="7" :lg="6">
            <el-form-item label="用哪个 Agent">
              <el-select v-model="form.agentKey" style="width: 100%" placeholder="选择 Agent">
                <el-option
                  v-for="a in dispatchable"
                  :key="a.agentKey"
                  :label="`${a.displayName} · ${a.statusLabel}`"
                  :value="a.agentKey"
                />
              </el-select>
              <div v-if="!dispatchable.length" class="warn-line">
                当前没有 Agent 能接任务，先去「Agent 管理」检查状态
              </div>
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="24" :md="10" :lg="10">
            <el-form-item label="在哪个目录里改">
              <el-input v-model="form.cwd" placeholder="/home/wangchong/ai-hub/worktrees/task-10001">
                <template #prepend>/</template>
              </el-input>
              <div class="hint-line">
                必须是 /home/wangchong/ai-hub 下的 Linux 路径；Agent 会把这里的文件真的改掉
              </div>
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="24" :md="7" :lg="8">
            <el-form-item label="让它做什么">
              <div class="run-actions">
                <el-button
                  type="primary"
                  :loading="starting"
                  :disabled="!canRun"
                  @click="onExec"
                >
                  {{ starting ? '正在发起…' : '开始执行' }}
                </el-button>
                <el-button v-if="current && !isTerminal" type="danger" plain @click="onCancel">
                  取消
                </el-button>
              </div>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item>
          <el-input
            v-model="form.prompt"
            type="textarea"
            :rows="3"
            placeholder="例如：读取 App.java，新增一个返回 &quot;hi&quot; 的 greet 方法，不要改动其他代码"
          />
        </el-form-item>
      </el-form>
    </el-card>

    <el-row :gutter="16" style="margin-top: 16px">
      <!-- 左：执行历史。点一行看详情 -->
      <el-col :xs="24" :sm="24" :md="9" :lg="8">
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-head">
              <b>执行记录</b>
              <el-button text size="small" :loading="loadingList" @click="loadRuns">刷新</el-button>
            </div>
          </template>
          <div v-if="!runs.length" class="empty">还没有执行记录</div>
          <div
            v-for="r in runs"
            :key="r.runNo"
            class="run-item"
            :class="{ active: current?.runNo === r.runNo }"
            @click="selectRun(r.runNo)"
          >
            <div class="run-line1">
              <code>{{ r.runNo }}</code>
              <el-tag size="small" :type="runTagType(r.status)" effect="light">{{ r.statusLabel }}</el-tag>
            </div>
            <div class="run-prompt">{{ r.prompt }}</div>
            <div class="run-meta">
              <span>{{ r.agentKey }}</span>
              <span v-if="r.durationMs !== null">{{ (r.durationMs / 1000).toFixed(1) }}s</span>
              <span v-if="r.filesChanged !== null">改 {{ r.filesChanged }} 个文件</span>
            </div>
          </div>
        </el-card>
      </el-col>

      <!-- 右：详情 + 实时日志 -->
      <el-col :xs="24" :sm="24" :md="15" :lg="16">
        <el-card shadow="never" class="panel">
          <template #header>
            <div class="panel-head">
              <b>{{ current ? current.runNo : '执行详情' }}</b>
              <div v-if="current">
                <el-tag :type="runTagType(current.status)" effect="dark">{{ current.statusLabel }}</el-tag>
                <el-tag v-if="streaming" size="small" type="success" effect="plain" style="margin-left: 8px">
                  实时
                </el-tag>
              </div>
            </div>
          </template>

          <div v-if="!current" class="empty">
            选一条执行记录，或直接在上方发起一次执行
          </div>

          <template v-else>
            <!-- 结论区：先说清成没成、改了什么 -->
            <el-row :gutter="12" class="stat-row">
              <el-col :span="6">
                <div class="stat">
                  <div class="stat-val">{{ current.filesChanged ?? '—' }}</div>
                  <div class="stat-lb">改动文件</div>
                </div>
              </el-col>
              <el-col :span="6">
                <div class="stat">
                  <div class="stat-val ok">+{{ current.addedLines ?? 0 }}</div>
                  <div class="stat-lb">新增行</div>
                </div>
              </el-col>
              <el-col :span="6">
                <div class="stat">
                  <div class="stat-val bad">-{{ current.deletedLines ?? 0 }}</div>
                  <div class="stat-lb">删除行</div>
                </div>
              </el-col>
              <el-col :span="6">
                <div class="stat">
                  <div class="stat-val">{{ durationText }}</div>
                  <div class="stat-lb">耗时</div>
                </div>
              </el-col>
            </el-row>

            <el-alert
              v-if="current.outOfBoundFiles"
              type="error"
              :closable="false"
              show-icon
              style="margin-bottom: 12px"
              title="检测到工作目录之外的改动"
              :description="current.outOfBoundFiles"
            />

            <div class="block">
              <div class="block-title">指令</div>
              <div class="prompt-text">{{ current.prompt }}</div>
            </div>

            <div v-if="current.output" class="block">
              <div class="block-title">Agent 的结论</div>
              <div class="output-text">{{ current.output }}</div>
            </div>

            <div v-if="current.error" class="block">
              <div class="block-title">错误</div>
              <div class="error-text">{{ current.error }}</div>
            </div>

            <div class="block">
              <div class="block-head">
                <span class="block-title">执行日志</span>
                <span class="tiny">
                  stopReason={{ current.stopReason ?? '—' }} · token
                  {{ current.inputTokens ?? 0 }} 进 / {{ current.outputTokens ?? 0 }} 出
                </span>
              </div>
              <div ref="logBox" class="log-box">
                <div v-if="!logs.length" class="log-empty">等待输出…</div>
                <div v-for="(l, i) in logs" :key="`${l.seq}-${i}`" class="log-line" :class="logClass(l.kind)">
                  <span class="log-kind">{{ l.kind }}</span>
                  <span class="log-text">{{ l.content }}</span>
                </div>
              </div>
            </div>
          </template>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listAgents, type AgentView } from '@/api/agent'
import {
  cancelRun,
  execAgent,
  getRun,
  getRunLogs,
  listRuns,
  openRunStream,
  type RunLogView,
  type RunView
} from '@/api/agentRun'

const form = reactive({
  agentKey: '',
  cwd: '/home/wangchong/ai-hub/worktrees/demo-run',
  prompt: ''
})

const agents = ref<AgentView[]>([])
const runs = ref<RunView[]>([])
const current = ref<RunView | null>(null)
const logs = ref<RunLogView[]>([])
const starting = ref(false)
const loadingList = ref(false)
const streaming = ref(false)
const logBox = ref<HTMLElement | null>(null)

let es: EventSource | null = null
let poller: number | null = null

/** 只允许派活的 Agent 出现在下拉里，避免用户选了才被告知不能用 */
const dispatchable = computed(() => agents.value.filter((a) => a.dispatchable))

const canRun = computed(() => !!form.agentKey && !!form.cwd.trim() && !!form.prompt.trim())

const isTerminal = computed(() =>
  current.value ? ['SUCCESS', 'FAILED', 'CANCELLED', 'TIMEOUT'].includes(current.value.status) : true
)

const durationText = computed(() => {
  const ms = current.value?.durationMs
  if (ms === null || ms === undefined) return '—'
  return ms < 1000 ? `${ms}ms` : `${(ms / 1000).toFixed(1)}s`
})

async function loadAgents() {
  try {
    const res = await listAgents()
    agents.value = res.items
    if (!form.agentKey && dispatchable.value.length) {
      form.agentKey = dispatchable.value[0].agentKey
    }
  } catch (e) {
    ElMessage.error((e as Error).message || '读取 Agent 失败')
  }
}

async function loadRuns() {
  loadingList.value = true
  try {
    runs.value = await listRuns(30)
  } catch (e) {
    ElMessage.error((e as Error).message || '读取执行记录失败')
  } finally {
    loadingList.value = false
  }
}

async function onExec() {
  starting.value = true
  try {
    const run = await execAgent({ ...form })
    ElMessage.success(`已发起 ${run.runNo}`)
    current.value = run
    logs.value = []
    await loadRuns()
    connect(run.runNo)
  } catch (e) {
    ElMessage.error((e as Error).message || '发起执行失败')
  } finally {
    starting.value = false
  }
}

async function onCancel() {
  if (!current.value) return
  try {
    await ElMessageBox.confirm(
      '取消后 Agent 会收到中断信号并自行收尾，已改动的文件不会自动还原。确认取消？',
      '取消执行',
      { type: 'warning', confirmButtonText: '取消执行', cancelButtonText: '继续跑' }
    )
  } catch {
    return
  }
  try {
    await cancelRun(current.value.runNo)
    ElMessage.success('已发送取消请求')
  } catch (e) {
    ElMessage.error((e as Error).message || '取消失败')
  }
}

function selectRun(runNo: string) {
  const r = runs.value.find((x) => x.runNo === runNo)
  if (!r) return
  current.value = r
  connect(runNo)
}

/**
 * 连接实时日志。
 *
 * 说明：后端会先把库里的日志回放一遍再推实时，因此这里先清空本地即可，
 * 不需要自己去调 /logs 拼历史（两处都取会重复）。
 */
async function connect(runNo: string) {
  closeStream()
  current.value = await getRun(runNo)
  logs.value = []
  streaming.value = true

  const token = localStorage.getItem('aihub_token') || ''
  es = openRunStream(runNo, token)

  es.addEventListener('DONE', (ev) => {
    try {
      current.value = JSON.parse((ev as MessageEvent).data) as RunView
    } catch {
      /* DONE 携带的完整详情解析失败不影响日志展示 */
    }
    streaming.value = false
    closeStream()
    loadRuns()
  })

  // 后端把日志的 kind 当事件名发出来，这里逐个监听。
  // NOTICE 是"Agent 启动提示已从正文剥离"的那一类，也必须监听，
  // 否则排障时实时流里看不到它（历史回放能看到，实时看不到，很误导）。
  const kinds = ['LIFECYCLE', 'MESSAGE', 'THOUGHT', 'TOOL', 'PERMISSION', 'USAGE', 'ERROR', 'FS', 'NOTICE']
  for (const k of kinds) {
    es.addEventListener(k, (ev) => {
      try {
        pushLog(JSON.parse((ev as MessageEvent).data) as RunLogView)
      } catch {
        /* 单条解析失败不该中断整个流 */
      }
    })
  }

  es.onerror = () => {
    // EventSource 会自动重连；执行已结束的话下面轮询会把它纠正回来
    streaming.value = false
  }

  // 兜底：万一 SSE 断掉（例如执行结束时连接被服务端关闭），靠轮询把终态取回来
  poller = window.setInterval(async () => {
    if (!current.value) return
    if (isTerminal.value) {
      stopPolling()
      return
    }
    try {
      const fresh = await getRun(runNo)
      current.value = fresh
      if (['SUCCESS', 'FAILED', 'CANCELLED', 'TIMEOUT'].includes(fresh.status)) {
        stopPolling()
        streaming.value = false
        if (!logs.value.length) {
          logs.value = await getRunLogs(runNo)
        }
        loadRuns()
      }
    } catch {
      /* 轮询失败下轮再试 */
    }
  }, 4000)
}

function pushLog(l: RunLogView) {
  logs.value.push(l)
  nextTick(() => {
    if (logBox.value) logBox.value.scrollTop = logBox.value.scrollHeight
  })
}

function closeStream() {
  if (es) {
    es.close()
    es = null
  }
  stopPolling()
}

function stopPolling() {
  if (poller !== null) {
    window.clearInterval(poller)
    poller = null
  }
}

function runTagType(status: string) {
  switch (status) {
    case 'SUCCESS':
      return 'success'
    case 'FAILED':
      return 'danger'
    case 'CANCELLED':
    case 'TIMEOUT':
      return 'warning'
    case 'RUNNING':
      return 'primary'
    default:
      return 'info'
  }
}

function logClass(kind: string) {
  return `log-${kind.toLowerCase()}`
}

onMounted(async () => {
  await Promise.all([loadAgents(), loadRuns()])
  // 支持 /agents/console?run=RUN-10004 直接打开某次执行，
  // 这样从通知、聊天记录里点链接就能跳到具体那一次，不用自己在列表里找
  const target = new URLSearchParams(window.location.search).get('run')
  if (target && runs.value.some((r) => r.runNo === target)) {
    selectRun(target)
  }
})

onBeforeUnmount(closeStream)
</script>

<style scoped>
.exec-card :deep(.el-form-item) {
  margin-bottom: 8px;
}
.run-actions {
  display: flex;
  gap: 8px;
  align-items: center;
}
.warn-line {
  color: var(--warning);
  font-size: 12px;
  line-height: 1.6;
}
.hint-line {
  color: var(--ink-500);
  font-size: 12px;
  line-height: 1.6;
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.panel :deep(.el-card__body) {
  padding: 12px 16px;
}
.empty {
  color: var(--ink-400);
  font-size: 13px;
  padding: 24px 0;
  text-align: center;
}

.run-item {
  padding: 10px 12px;
  border-radius: 6px;
  cursor: pointer;
  border: 1px solid transparent;
}
.run-item:hover {
  background: var(--bg-subtle);
}
.run-item.active {
  background: var(--brand-50);
  border-color: #b3d8ff;
}
.run-line1 {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.run-prompt {
  font-size: 12px;
  color: var(--ink-600);
  margin: 4px 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.run-meta {
  display: flex;
  gap: 12px;
  font-size: 12px;
  color: var(--ink-400);
}

.stat-row {
  margin-bottom: 12px;
}
.stat {
  background: var(--bg-subtle);
  border-radius: 6px;
  padding: 10px;
  text-align: center;
}
.stat-val {
  font-size: 20px;
  font-weight: 600;
  color: var(--ink-900);
}
.stat-val.ok {
  color: var(--success);
}
.stat-val.bad {
  color: var(--danger);
}
.stat-lb {
  font-size: 12px;
  color: var(--ink-500);
  margin-top: 2px;
}

.block {
  margin-top: 12px;
}
.block-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
}
.block-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink-900);
  margin-bottom: 6px;
}
.tiny {
  font-size: 12px;
  color: var(--ink-500);
}
.prompt-text {
  background: var(--bg-subtle);
  border-left: 3px solid var(--brand-500);
  padding: 8px 12px;
  font-size: 13px;
  color: var(--ink-900);
  white-space: pre-wrap;
  word-break: break-word;
}
.output-text {
  background: var(--success-bg);
  border-left: 3px solid var(--success);
  padding: 8px 12px;
  font-size: 13px;
  white-space: pre-wrap;
  word-break: break-word;
}
.error-text {
  background: var(--danger-bg);
  border-left: 3px solid var(--danger);
  padding: 8px 12px;
  font-size: 13px;
  color: var(--danger-dark);
  white-space: pre-wrap;
  word-break: break-word;
}

.log-box {
  background: #1e1e1e;
  border-radius: 6px;
  padding: 10px 12px;
  height: 320px;
  overflow-y: auto;
  font-family: 'JetBrains Mono', Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.7;
}
.log-empty {
  color: #666;
}
.log-line {
  display: flex;
  gap: 8px;
}
.log-kind {
  flex: 0 0 88px;
  color: #569cd6;
}
.log-text {
  color: #d4d4d4;
  white-space: pre-wrap;
  word-break: break-all;
}
.log-message .log-text {
  color: #ce9178;
}
.log-tool .log-kind {
  color: #4ec9b0;
}
.log-error .log-text,
.log-error .log-kind {
  color: #f48771;
}
.log-fs .log-kind {
  color: #dcdcaa;
}
.log-usage .log-kind {
  color: #808080;
}
.log-lifecycle .log-kind {
  color: #808080;
}
/* NOTICE：Agent 自己吐的启动告警，已从正文剥离，排障时才需要看 */
.log-notice .log-kind,
.log-notice .log-text {
  color: #b5a642;
}
.log-notice {
  opacity: 0.85;
}
</style>
