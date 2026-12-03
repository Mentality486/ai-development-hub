<template>
  <div v-loading="loading" class="monitor">
    <!-- 标题在上方顶栏，这里只放"什么时候取的数"和刷新，不重复写一遍页面名 -->
    <div class="toolbar">
      <span class="toolbar__note">
        指标来自一次
        <code class="mono">GET /api/monitor/overview</code>，不缓存 ——
        显示"3 个任务运行中"而实际早已挂掉，比不显示更糟。
      </span>
      <span class="toolbar__side">
        <span v-if="data" class="stamp">数据时间 {{ data.generatedAt }}</span>
        <el-button size="small" :loading="loading" @click="reload">刷新</el-button>
      </span>
    </div>

    <!-- 告警：没有异常时也占一行，让人知道"这里是查过的"，而不是"这里没做" -->
    <template v-if="alerts.length">
      <el-alert
        v-for="(a, i) in alerts"
        :key="`${a.kind}-${i}`"
        :type="alertType(a.level)"
        :closable="false"
        show-icon
        class="alert"
      >
        <div class="alert-row">
          <div class="alert-main">
            <b>{{ a.message }}</b>
            <div class="alert-hint">{{ a.hint }}</div>
          </div>
          <el-tag size="small" :type="alertType(a.level)" effect="plain">{{ kindLabel(a.kind) }}</el-tag>
        </div>
      </el-alert>
    </template>
    <div v-else-if="data" class="all-clear">
      <span class="all-clear__dot"></span>
      没有发现异常，可接任务的 Agent {{ data.agents.dispatchable }} 台。
    </div>

    <!-- 四个指标：数字大、说明小，扫一眼就知道该不该往下看 -->
    <div class="stats">
      <div class="stat">
        <div class="stat__label">Agent</div>
        <div class="stat__value">{{ data?.agents.total ?? '—' }}</div>
        <div class="stat__sub">
          可接任务 <b>{{ data?.agents.dispatchable ?? 0 }}</b>
          <span class="sep">·</span> 在线 {{ data?.agents.byStatus?.ONLINE ?? 0 }}
        </div>
      </div>
      <div class="stat">
        <div class="stat__label">今日任务</div>
        <div class="stat__value">{{ data?.tasks.today ?? '—' }}</div>
        <div class="stat__sub">
          执行中 <b>{{ data?.tasks.running ?? 0 }}</b>
          <span class="sep">·</span> 排队 {{ data?.tasks.queued ?? 0 }}
        </div>
      </div>
      <div class="stat">
        <div class="stat__label">今日执行</div>
        <div class="stat__value">{{ data?.runs.today ?? '—' }}</div>
        <div class="stat__sub">
          失败 <b :class="{ 'is-bad': (data?.runs.failedToday ?? 0) > 0 }">{{ data?.runs.failedToday ?? 0 }}</b>
          <span class="sep">·</span> 空跑 {{ data?.runs.emptyOutputToday ?? 0 }}
        </div>
      </div>
      <div class="stat stat--link" @click="$router.push('/wechat')">
        <div class="stat__label">微信</div>
        <div class="stat__value" :class="channelCls">{{ channelText }}</div>
        <div class="stat__sub">
          今日收发 {{ data?.channels.inboundToday ?? 0 }} / {{ data?.channels.outboundToday ?? 0 }}
        </div>
      </div>
    </div>

    <div class="cols">
      <section class="panel">
        <header class="panel__head">
          <span>待办</span>
          <el-button
            v-if="(data?.approvals.pending ?? 0) > 0"
            text
            size="small"
            @click="$router.push('/approvals')"
          >
            去审批中心 →
          </el-button>
        </header>
        <div class="kv" v-for="r in todoRows" :key="r.label">
          <span>{{ r.label }}</span>
          <b :class="{ 'is-bad': r.bad, 'is-warn': r.warn, 'is-zero': !r.bad && !r.warn && !r.value }">
            {{ r.value }}
          </b>
        </div>
      </section>

      <section class="panel">
        <header class="panel__head">
          <span>近 7 天任务</span>
          <span class="panel__meta">{{ weekTotal }} 个</span>
        </header>
        <div v-if="!weekTotal" class="empty-note">这 7 天还没有任务。</div>
        <div v-else class="spark">
          <div v-for="d in data?.tasks.daily ?? []" :key="d.day" class="spark-col">
            <div class="spark-bars">
              <div
                v-if="d.success"
                class="spark-bar spark-bar--ok"
                :style="{ height: height(d.success) }"
                :title="`${d.day} 成功 ${d.success}`"
              ></div>
              <div
                v-if="d.failed"
                class="spark-bar spark-bar--bad"
                :style="{ height: height(d.failed) }"
                :title="`${d.day} 失败 ${d.failed}`"
              ></div>
              <span v-if="!d.success && !d.failed" class="spark-bar spark-bar--none"></span>
            </div>
            <div class="spark-label">{{ (d.day || d.date).slice(5) }}</div>
          </div>
        </div>
        <div class="legend">
          <span><i class="dot dot--ok"></i>成功</span>
          <span><i class="dot dot--bad"></i>失败</span>
        </div>
      </section>
    </div>

    <section class="panel">
      <header class="panel__head">
        <span>各 Agent 今日表现</span>
        <el-button text size="small" @click="$router.push('/agents')">去 Agent 管理 →</el-button>
      </header>
      <el-table :data="data?.agents.rows ?? []" size="small" empty-text="没有已注册的 Agent">
        <el-table-column prop="display_name" label="名称" min-width="130">
          <template #default="{ row }">
            <span>{{ row.display_name }}</span>
            <el-tag v-if="row.status === 'ERROR'" size="small" type="danger" class="ml-6">异常</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="110">
          <template #default="{ row }">
            <span class="dot-inline" :class="statusCls(row.status)"></span>{{ statusLabel(row.status) }}
          </template>
        </el-table-column>
        <el-table-column label="会话" width="90">
          <template #default="{ row }">
            <span class="tabular">{{ row.current_sessions ?? 0 }}/{{ row.max_concurrency ?? '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="模型" min-width="180">
          <template #default="{ row }">
            <code class="mono">{{ row.model_override || row.model || '—' }}</code>
            <el-tag v-if="row.model_override" size="small" effect="plain" class="ml-6">指定</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最近错误" min-width="200">
          <template #default="{ row }">
            <el-tooltip v-if="row.last_error" :content="row.last_error" placement="top">
              <span class="err">{{ errSummary(row.last_error) }}</span>
            </el-tooltip>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <section class="panel">
      <header class="panel__head">
        <span>最近任务</span>
        <el-button text size="small" @click="$router.push('/tasks')">全部任务 →</el-button>
      </header>
      <el-table :data="data?.tasks.recent ?? []" size="small" empty-text="还没有任务">
        <el-table-column prop="task_no" label="编号" width="132">
          <template #default="{ row }">
            <span class="mono">{{ row.task_no }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="title" label="标题" min-width="220" show-overflow-tooltip />
        <el-table-column prop="status" label="状态" width="110">
          <template #default="{ row }">
            <span class="dot-inline" :class="statusCls(row.status)"></span>{{ statusLabel(row.status) }}
          </template>
        </el-table-column>
        <el-table-column prop="complexity" label="复杂度" width="90">
          <template #default="{ row }">
            <!-- 直接渲染 row.complexity 时页面上是 COMPLEX / SIMPLE 原文，
                 而任务页显示的是「复杂」「简单」—— 同一份数据两个写法 -->
            <span class="muted-sm">{{ complexityLabel(row.complexity) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="错误" min-width="180">
          <template #default="{ row }">
            <el-tooltip v-if="row.error_message" :content="row.error_message" placement="top">
              <span class="err">{{ errSummary(row.error_message) }}</span>
            </el-tooltip>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$router.push(`/tasks/${row.task_no}`)">
              详情
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getOverview, type Alert, type AlertLevel, type Overview } from '@/api/monitor'

const data = ref<Overview | null>(null)
const loading = ref(false)

const alerts = computed<Alert[]>(() => data.value?.alerts ?? [])

const weekTotal = computed(() =>
  (data.value?.tasks.daily ?? []).reduce((s, d) => s + (d.total ?? 0), 0)
)

const channelText = computed(() => {
  if (!data.value) return '—'
  const c = data.value.channels
  if (c.total === 0) return '未配置'
  if (c.online > 0) return '已连接'
  return '未登录'
})

const channelCls = computed(() => {
  if (!data.value) return ''
  return data.value.channels.online > 0 ? 'is-ok' : 'is-muted'
})

/**
 * 待办行统一在这里定义，避免模板里重复四遍同样的取数表达式。
 * `bad` 表示"不为 0 就是问题"，`warn` 表示"不为 0 值得看一眼"。
 */
const todoRows = computed(() => {
  const a = data.value?.approvals
  const c = data.value?.channels
  const m = data.value?.memory
  return [
    { label: '待审审批', value: a?.pending ?? 0, bad: false, warn: (a?.pending ?? 0) > 0 },
    { label: '其中高风险', value: a?.critical ?? 0, bad: (a?.critical ?? 0) > 0, warn: false },
    { label: '30 分钟内过期', value: a?.expiringSoon ?? 0, bad: (a?.expiringSoon ?? 0) > 0, warn: false },
    { label: '未回复的微信', value: c?.unansweredToday ?? 0, bad: (c?.unansweredToday ?? 0) > 0, warn: false },
    { label: '记忆条数', value: `${m?.active ?? 0} 生效 / ${m?.archived ?? 0} 归档`, bad: false, warn: false }
  ]
})

const STATUS_LABEL: Record<string, string> = {
  NOT_INSTALLED: '未安装',
  INSTALLED: '已安装',
  UNAUTHENTICATED: '未认证',
  CONNECTABLE: '可连接',
  ONLINE: '在线',
  BUSY: '忙碌',
  OFFLINE: '离线',
  ERROR: '异常',
  UNSUPPORTED: '不支持',
  CREATED: '已创建',
  ANALYZING: '分析中',
  WAITING_APPROVAL: '待审批',
  QUEUED: '排队中',
  RUNNING: '执行中',
  VERIFYING: '验收中',
  SUCCESS: '成功',
  FAILED: '失败',
  CANCELLED: '已取消',
  PAUSED: '已暂停'
}

const KIND_LABEL: Record<string, string> = {
  NO_AGENT: '无可用 Agent',
  NO_DISPATCHABLE: '无空闲 Agent',
  STUCK_TASK: '任务卡住',
  APPROVAL: '待审批',
  APPROVAL_EXPIRING: '审批将过期',
  AGENT_ERROR: 'Agent 异常',
  EMPTY_OUTPUT: '空执行',
  RUN_FAILURES: '执行失败',
  UNANSWERED: '消息未回复'
}

function statusLabel(s: string) {
  return STATUS_LABEL[s] ?? s
}

function kindLabel(k: string) {
  return KIND_LABEL[k] ?? k
}

/** 复杂度中文。后端 TaskType.complexityLabel 也有一份，但监控接口返回的是原始枚举。 */
function complexityLabel(c: string | null | undefined) {
  if (!c) return '—'
  return { SIMPLE: '简单', MEDIUM: '中等', COMPLEX: '复杂' }[c] ?? c
}

/** 状态色：只区分「能干活 / 要人管 / 不可用」三档，细分没意义 */
function statusCls(s: string) {
  if (s === 'ONLINE' || s === 'SUCCESS') return 'ok'
  if (s === 'BUSY' || s === 'RUNNING' || s === 'QUEUED' || s === 'VERIFYING') return 'warn'
  if (s === 'ERROR' || s === 'FAILED' || s === 'OFFLINE' || s === 'CANCELLED') return 'bad'
  return 'info'
}

function alertType(l: AlertLevel) {
  if (l === 'CRITICAL') return 'error'
  if (l === 'WARN') return 'warning'
  return 'info'
}

/** 错误信息只留第一行：Maven / Agent 的报错后面几十行堆栈在表格里没有意义 */
function errSummary(msg: string | null) {
  if (!msg) return ''
  const first = msg.split('\n').find((l) => l.trim()) ?? msg
  const clean = first.replace(/^\s*\[(ERROR|WARN)\]\s*/, '').trim()
  return clean.length > 70 ? clean.slice(0, 70) + '…' : clean
}

/** 柱高按当日最大值归一，全 0 时不撑满 */
function height(v: number) {
  const daily = data.value?.tasks.daily ?? []
  const max = Math.max(1, ...daily.map((d) => d.success + d.failed))
  return `${Math.max(3, Math.round((v / max) * 64))}px`
}

async function reload() {
  loading.value = true
  try {
    data.value = await getOverview()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

onMounted(reload)
</script>

<style scoped>
.monitor {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  min-height: 30px;
}
.toolbar__note {
  font-size: var(--text-xs);
  color: var(--ink-400);
  line-height: 1.6;
}
.toolbar__note code {
  color: var(--ink-500);
}
.toolbar__side {
  display: flex;
  align-items: center;
  gap: 12px;
  flex: 0 0 auto;
}
.stamp {
  font-size: var(--text-xs);
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}

/* ---- 告警 ---- */
.alert {
  margin-bottom: 0;
}
.alert :deep(.el-alert__content) {
  width: 100%;
}
.alert-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.alert-main {
  min-width: 0;
}
.alert-hint {
  font-size: var(--text-xs);
  opacity: 0.9;
  margin-top: 2px;
  line-height: 1.6;
}
.all-clear {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  border-radius: var(--radius);
  border: 1px solid var(--border-ok);
  background: var(--success-bg);
  color: var(--success-dark);
  font-size: var(--text-sm);
}
.all-clear__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--success);
  flex: 0 0 auto;
}

/* ---- 指标卡 ---- */
.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
.stat {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: 16px 18px;
}
.stat--link {
  cursor: pointer;
  transition: border-color 0.15s ease;
}
.stat--link:hover {
  border-color: var(--brand-200);
}
.stat__label {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.stat__value {
  font-size: var(--text-2xl);
  font-weight: 600;
  line-height: 1.2;
  margin: 8px 0 6px;
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
}
.stat__value.is-ok {
  color: var(--success-dark);
}
.stat__value.is-muted {
  color: var(--ink-400);
  font-size: var(--text-lg);
}
.stat__sub {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.stat__sub b {
  color: var(--ink-800);
  font-weight: 600;
}
.stat__sub b.is-bad {
  color: var(--danger);
}
.sep {
  margin: 0 5px;
  color: var(--ink-300);
}

/* ---- 两列 ---- */
.cols {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 16px;
}
.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: 16px 18px 18px;
}
.panel__head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
  margin-bottom: 10px;
}
.panel__meta {
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.panel .el-table {
  margin: 0 -18px -18px;
  width: calc(100% + 36px);
}
.empty-note {
  padding: 28px 0;
  text-align: center;
  font-size: var(--text-sm);
  color: var(--ink-400);
}

.kv {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  font-size: var(--text-sm);
  padding: 7px 0;
  color: var(--ink-600);
  border-bottom: 1px dashed var(--ink-100);
}
.kv:last-child {
  border-bottom: 0;
}
.kv b {
  font-weight: 600;
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
}
.kv b.is-bad {
  color: var(--danger);
}
.kv b.is-warn {
  color: var(--warning);
}
.kv b.is-zero {
  color: var(--ink-300);
  font-weight: 400;
}

/* ---- 7 天柱图 ---- */
.spark {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  height: 96px;
  padding-top: 6px;
}
.spark-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-end;
  height: 100%;
  min-width: 0;
}
.spark-bars {
  display: flex;
  align-items: flex-end;
  justify-content: center;
  gap: 3px;
  height: 68px;
  width: 100%;
}
.spark-bar {
  width: 11px;
  border-radius: 3px 3px 0 0;
  transition: height 0.2s ease;
}
.spark-bar--ok {
  background: var(--success);
}
.spark-bar--bad {
  background: var(--danger);
}
.spark-bar--none {
  width: 11px;
  height: 3px;
  background: var(--ink-100);
  border-radius: 2px;
}
.spark-label {
  font-size: 11px;
  color: var(--ink-400);
  margin-top: 8px;
  font-variant-numeric: tabular-nums;
}
.legend {
  display: flex;
  gap: 16px;
  font-size: var(--text-xs);
  color: var(--ink-500);
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid var(--ink-100);
}
.dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 2px;
  margin-right: 5px;
}
.dot--ok {
  background: var(--success);
}
.dot--bad {
  background: var(--danger);
}

/* ---- 表格里的状态点 ---- */
.dot-inline {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  margin-right: 6px;
  vertical-align: 1px;
  background: var(--ink-300);
}
.dot-inline.ok {
  background: var(--success);
}
.dot-inline.warn {
  background: var(--warning);
}
.dot-inline.bad {
  background: var(--danger);
}
.dot-inline.info {
  background: var(--ink-300);
}
.err {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--danger);
  font-size: var(--text-xs);
}
.ml-6 {
  margin-left: 6px;
}

@media (max-width: 1100px) {
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .cols {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 640px) {
  .stats {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
