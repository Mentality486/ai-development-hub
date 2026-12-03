<template>
  <div class="page">
    <!-- 上方：选 Agent、写目录、写指令，一个按钮发起。四个动作，没有第五个。 -->
    <section class="panel launch">
      <header class="panel__head">
        <div>
          <h2 class="panel__title">发起一次执行</h2>
          <p class="panel__sub">
            这是绕开任务流程的直连通道 —— 不建任务、不派单、不验收，只把这句话原样交给 Agent。
            日常干活请用「任务管理」，那里有 worktree 隔离与结果留痕。
          </p>
        </div>
        <el-button v-if="current && !isTerminal" type="danger" plain size="small" @click="onCancel">
          取消当前执行
        </el-button>
      </header>

      <div class="launch__grid">
        <label class="field">
          <span class="field__lb">用哪个 Agent</span>
          <el-select v-model="form.agentKey" placeholder="选择 Agent" style="width: 100%">
            <el-option
              v-for="a in dispatchable"
              :key="a.agentKey"
              :label="`${a.displayName} · ${a.statusLabel}`"
              :value="a.agentKey"
            />
          </el-select>
          <span v-if="!dispatchable.length" class="field__hint field__hint--warn">
            当前没有 Agent 能接任务，先去「Agent 管理」检查状态
          </span>
        </label>

        <label class="field">
          <span class="field__lb">在哪个目录里改</span>
          <el-input v-model="form.cwd" placeholder="/home/wangchong/ai-hub/worktrees/task-10001">
            <template #prepend>/</template>
          </el-input>
          <span class="field__hint">
            必须是 <code>~/ai-hub</code> 下的 Linux 路径；Agent 会把这里的文件真的改掉
          </span>
        </label>

        <div class="field field--act">
          <el-button type="primary" :loading="starting" :disabled="!canRun" @click="onExec">
            {{ starting ? '正在发起…' : '开始执行' }}
          </el-button>
        </div>
      </div>

      <label class="field field--wide">
        <span class="field__lb">让它做什么</span>
        <el-input
          v-model="form.prompt"
          type="textarea"
          :rows="3"
          resize="vertical"
          placeholder="例如：读取 App.java，新增一个返回 &quot;hi&quot; 的 greet 方法，不要改动其他代码"
        />
      </label>
    </section>

    <div class="cols">
      <!-- 左：执行记录 -->
      <section class="panel runs">
        <header class="panel__head">
          <h2 class="panel__title">
            执行记录 <span class="panel__count">{{ runs.length }}</span>
          </h2>
          <el-button text size="small" :loading="loadingList" @click="loadRuns">刷新</el-button>
        </header>

        <div v-if="!runs.length" class="blank">还没有执行记录</div>
        <div
          v-for="r in runs"
          :key="r.runNo"
          class="run"
          :class="{ 'is-active': current?.runNo === r.runNo }"
          @click="selectRun(r.runNo)"
        >
          <div class="run__top">
            <code class="mono">{{ r.runNo }}</code>
            <span class="pill" :class="'pill--' + runTone(r.status)">{{ r.statusLabel }}</span>
          </div>
          <div class="run__prompt">{{ brief(r.prompt) }}</div>
          <div class="run__meta">
            <span>{{ r.agentKey }}</span>
            <span v-if="r.durationMs !== null">{{ (r.durationMs / 1000).toFixed(1) }}s</span>
            <span v-if="r.filesChanged !== null">改 {{ r.filesChanged }} 个文件</span>
          </div>
        </div>
      </section>

      <!-- 右：详情 + 实时日志 -->
      <section class="panel detail">
        <header class="panel__head">
          <h2 class="panel__title">
            <template v-if="current">{{ current.runNo }}</template>
            <template v-else>执行详情</template>
          </h2>
          <div v-if="current" class="head-tags">
            <span class="pill" :class="'pill--' + runTone(current.status)">{{ current.statusLabel }}</span>
            <span v-if="streaming" class="pill pill--live">
              <i class="live-dot" />实时
            </span>
          </div>
        </header>

        <div v-if="!current" class="blank">选一条执行记录，或直接在上方发起一次执行</div>

        <template v-else>
          <!-- 结论区：先说清成没成、改了什么 -->
          <div class="stats">
            <div class="stat">
              <div class="stat__v">{{ current.filesChanged ?? '—' }}</div>
              <div class="stat__l">改动文件</div>
            </div>
            <div class="stat">
              <div class="stat__v good">+{{ current.addedLines ?? 0 }}</div>
              <div class="stat__l">新增行</div>
            </div>
            <div class="stat">
              <div class="stat__v bad">-{{ current.deletedLines ?? 0 }}</div>
              <div class="stat__l">删除行</div>
            </div>
            <div class="stat">
              <div class="stat__v">{{ durationText }}</div>
              <div class="stat__l">耗时</div>
            </div>
          </div>

          <div v-if="current.outOfBoundFiles" class="alert alert--bad">
            <b>检测到工作目录之外的改动</b>
            <p>{{ current.outOfBoundFiles }}</p>
          </div>

          <div class="block">
            <div class="block__head">
              <span class="block__title">指令</span>
              <!-- 默认只显示需求本身；完整派发指令（含任务类型、路径、约束那些模板行）
                   藏在展开里。多数时候人只想确认"我让它干的是不是这件事"。 -->
              <button class="link-btn" @click="showFullPrompt = !showFullPrompt">
                {{ showFullPrompt ? '只看需求' : '看完整指令' }}
              </button>
            </div>
            <div class="quote quote--brand">{{ showFullPrompt ? current.prompt : brief(current.prompt) }}</div>
          </div>

          <div v-if="current.output" class="block">
            <div class="block__title">Agent 的结论</div>
            <div class="quote quote--ok">{{ current.output }}</div>
          </div>

          <div v-if="current.error" class="block">
            <div class="block__title">错误</div>
            <div class="quote quote--bad">{{ current.error }}</div>
          </div>

          <div class="block">
            <div class="block__head">
              <span class="block__title">执行日志</span>
              <span class="block__meta">
                stopReason={{ current.stopReason ?? '—' }} · token
                {{ current.inputTokens ?? 0 }} 进 / {{ current.outputTokens ?? 0 }} 出
              </span>
            </div>
            <!--
              日志区保持深色：这是终端输出的原文，浅底上读等宽文本会累眼，
              而且深色能让"这块是机器说的是原话"一眼区分开页面里其它卡片。
            -->
            <div ref="logBox" class="log">
              <div v-if="!logs.length" class="log__empty">等待输出…</div>
              <div v-for="(l, i) in logs" :key="`${l.seq}-${i}`" class="log__line" :class="logClass(l.kind)">
                <span class="log__kind">{{ l.kind }}</span>
                <span class="log__text">{{ l.content }}</span>
              </div>
            </div>
          </div>
        </template>
      </section>
    </div>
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
/** 指令区是否展开完整派发文本（默认只看需求那一句，见 brief()）。 */
const showFullPrompt = ref(false)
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
  // 换一条记录时把指令区收回"只看需求"，否则上一条的状态会带过来
  showFullPrompt.value = false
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

/** 状态 → 色调。PROCESSING/RUNNING 用品牌蓝，终态各一色。 */
function runTone(status: string) {
  switch (status) {
    case 'SUCCESS':
      return 'ok'
    case 'FAILED':
      return 'bad'
    case 'CANCELLED':
    case 'TIMEOUT':
      return 'warn'
    case 'RUNNING':
      return 'brand'
    default:
      return 'mute'
  }
}

/**
 * 执行记录里那一行摘要。
 *
 * 存下来的 prompt 不是用户当初敲的原话 —— 它是完整派发指令，开头几行固定是
 * 「任务类型：xxx」「用户原始需求：xxx」。原样首行展示列表里全是「任务类型：其他」，
 * 每条一模一样，等于没有摘要。这里把这两层壳剥掉，只留真正的需求文字。
 *
 * 注意不能简单 slice(0, N)：剥壳之后仍需单行省略，交给 CSS 的 ellipsis 做，
 * 这里只负责把换行压成空格。
 */
function brief(prompt: string | null | undefined): string {
  if (!prompt) return ''
  const lines = prompt.split('\n')
  // 找到「用户原始需求：」那一行，取它后面的内容（可能跨多行）
  const i = lines.findIndex((l) => l.includes('用户原始需求：'))
  const body = i >= 0 ? lines.slice(i).join(' ').replace(/^.*用户原始需求：/, '') : prompt
  return body.replace(/\s+/g, ' ').trim()
}

function logClass(kind: string) {  return `is-${kind.toLowerCase()}`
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
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
}
.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}
.panel__title {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__count {
  font-size: 11px;
  font-weight: 400;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.panel__sub {
  margin: 3px 0 0;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.7;
  max-width: 640px;
}

/* ------------------------------------------------------------------ 发起表单 */
.launch__grid {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr) auto;
  gap: var(--space-3);
  align-items: start;
}
.field {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.field--wide {
  margin-top: var(--space-3);
}
.field--act {
  padding-top: 20px;
}
.field__lb {
  font-size: 11px;
  color: var(--ink-400);
}
.field__hint {
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.6;
}
.field__hint--warn {
  color: var(--warning-dark);
}
.field__hint code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 10px;
}

/* ------------------------------------------------------------------ 两栏 */
.cols {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}

/* ------------------------------------------------------------------ 记录列表 */
.runs {
  max-height: calc(100vh - 300px);
  overflow-y: auto;
}
.run {
  padding: 9px var(--space-3);
  border-radius: var(--radius-sm);
  border: 1px solid transparent;
  cursor: pointer;
  transition: background 0.12s, border-color 0.12s;
}
.run:hover {
  background: var(--bg-subtle);
}
.run.is-active {
  background: var(--brand-50);
  border-color: var(--brand-200);
}
.run + .run {
  margin-top: 2px;
}
.run__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}
.run__prompt {
  margin: 4px 0 3px;
  font-size: 11px;
  color: var(--ink-600);
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.run__meta {
  display: flex;
  gap: var(--space-3);
  font-size: 10px;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}

/* ------------------------------------------------------------------ 详情 */
.head-tags {
  display: flex;
  align-items: center;
  gap: 6px;
}
.pill--live {
  background: var(--success-bg);
  color: var(--success-dark);
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.live-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--success);
  animation: pulse 1.4s infinite;
}
@keyframes pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.3; }
}

.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.stat {
  background: var(--bg-subtle);
  border-radius: var(--radius-sm);
  padding: 9px var(--space-2);
  text-align: center;
}
.stat__v {
  font-size: var(--text-xl);
  font-weight: 650;
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.01em;
}
.stat__v.good {
  color: var(--success-dark);
}
.stat__v.bad {
  color: var(--danger-dark);
}
.stat__l {
  margin-top: 1px;
  font-size: 10px;
  color: var(--ink-400);
}

.alert {
  margin-bottom: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  line-height: 1.7;
}
.alert--bad {
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
}
.alert--bad b {
  color: var(--danger-dark);
}
.alert p {
  margin: 2px 0 0;
  color: var(--ink-600);
  word-break: break-word;
}

.block {
  margin-top: var(--space-3);
}
.block__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
}
.block__title {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-700);
  margin-bottom: 5px;
}
.block__meta {
  font-size: 10px;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}

/* 文字型切换按钮：不能做成实心按钮，否则和「刷新」这种真正的动作抢注意力 */
.link-btn {
  padding: 0;
  border: none;
  background: none;
  font-size: 10px;
  color: var(--brand-600);
  cursor: pointer;
  font-family: inherit;
}
.link-btn:hover {
  color: var(--brand-700);
  text-decoration: underline;
}

/* 引用块：左侧一道 2px 色条，比整块底色更轻 */
.quote {
  padding: var(--space-2) var(--space-3);
  border-left: 2px solid var(--border-strong);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: var(--bg-subtle);
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-800);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 220px;
  overflow-y: auto;
}
.quote--brand {
  border-left-color: var(--brand-500);
}
.quote--ok {
  border-left-color: var(--success);
  background: var(--success-bg);
}
.quote--bad {
  border-left-color: var(--danger);
  background: var(--danger-bg);
  color: var(--danger-dark);
}

/* ------------------------------------------------------------------ 日志 */
.log {
  height: 340px;
  overflow-y: auto;
  border-radius: var(--radius-sm);
  background: var(--term-bg);
  padding: var(--space-2) var(--space-3);
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.7;
}
.log__empty {
  color: var(--term-dim);
}
.log__line {
  display: flex;
  gap: var(--space-2);
}
.log__kind {
  flex: 0 0 84px;
  color: var(--term-line);
  text-transform: uppercase;
  letter-spacing: 0.03em;
  font-size: 10px;
  padding-top: 2px;
}
.log__text {
  color: var(--term-fg);
  white-space: pre-wrap;
  word-break: break-word;
  min-width: 0;
}
/* 各类日志的着色，靠左侧 kind 区分，正文保持统一浅灰 —— 正文五颜六色反而看不清 */
.is-message .log__text {
  color: var(--term-fg);
}
.is-message .log__kind {
  color: var(--term-key);
}
.is-thought .log__text {
  color: var(--term-meta);
  font-style: italic;
}
.is-tool .log__kind {
  color: var(--term-ok);
}
.is-tool .log__text {
  color: var(--term-arg);
}
.is-permission .log__kind {
  color: var(--term-tag);
}
.is-error .log__kind,
.is-error .log__text {
  color: var(--term-err);
}
.is-fs .log__kind {
  color: var(--term-warn);
}
.is-usage .log__kind,
.is-lifecycle .log__kind {
  color: var(--term-dim);
}
/* NOTICE：Agent 自己吐的启动告警，已从正文剥离，排障时才需要看 */
.is-notice .log__kind,
.is-notice .log__text {
  color: var(--term-warn);
}
.is-notice {
  opacity: 0.9;
}

/* ------------------------------------------------------------------ 小件 */
.pill {
  display: inline-block;
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-600);
  white-space: nowrap;
}
.pill--ok {
  background: var(--success-bg);
  color: var(--success-dark);
}
.pill--bad {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.pill--warn {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.pill--brand {
  background: var(--brand-50);
  color: var(--brand-700);
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}

.mono {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--ink-700);
}

.blank {
  padding: var(--space-8) var(--space-3);
  text-align: center;
  font-size: var(--text-xs);
  color: var(--ink-400);
}

@media (max-width: 1180px) {
  .cols {
    grid-template-columns: minmax(0, 1fr);
  }
  .runs {
    max-height: 320px;
  }
}
@media (max-width: 860px) {
  .launch__grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .field--act {
    padding-top: 0;
  }
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
