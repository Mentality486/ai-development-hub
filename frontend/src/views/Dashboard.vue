<template>
  <div v-loading="loading">
    <!-- 自检横幅：只在"不能干活"或"有毛病"时出现。
         全绿时整块隐藏 —— 天天挂一句"一切正常"会让人学会无视它 -->
    <el-alert
      v-if="check && !check.ready"
      type="error"
      :closable="false"
      show-icon
      class="banner"
    >
      <template #title>
        <b>现在不能正常接任务</b>
        <span class="banner__hint">{{ check.badCount }} 项阻断</span>
      </template>
      <div v-for="(it, i) in badItems" :key="`bad-${i}`" class="check-row">
        <b>{{ it.name }}</b>：{{ it.detail }}
        <div v-if="it.fix" class="check-fix">↳ {{ it.fix }}</div>
      </div>
    </el-alert>

    <el-alert
      v-else-if="check && check.warnCount > 0"
      type="warning"
      :closable="false"
      show-icon
      class="banner"
    >
      <template #title>
        <b>有 {{ check.warnCount }} 项需要注意</b>
        <span class="banner__hint">不阻断，但会影响部分功能</span>
      </template>
      <div v-for="(it, i) in warnItems" :key="`warn-${i}`" class="check-row">
        <b>{{ it.name }}</b>：{{ it.detail }}
        <div v-if="it.fix" class="check-fix">↳ {{ it.fix }}</div>
      </div>
    </el-alert>

    <!-- 告警横幅：每条都带「该干什么」，否则它和背景噪音没区别 -->
    <el-alert
      v-for="(a, i) in alerts"
      :key="`${a.kind}-${i}`"
      :type="a.level === 'CRITICAL' ? 'error' : a.level === 'WARN' ? 'warning' : 'info'"
      :closable="false"
      show-icon
      class="banner"
    >
      <b>{{ a.message }}</b>
      <span class="banner__hint">{{ a.hint }}</span>
    </el-alert>

    <!-- 四个指标卡：数字是最重要的信息，所以给它最大的字号与最深的颜色；
         标签和补充说明一律降级为次要色。 -->
    <div class="stats">
      <div class="stat">
        <div class="stat__label">Agent 总数</div>
        <div class="stat__value">{{ data?.agents.total ?? '—' }}</div>
        <div class="stat__sub">可接任务 {{ data?.agents.dispatchable ?? 0 }} 台</div>
      </div>
      <div class="stat">
        <div class="stat__label">在线 Agent</div>
        <div class="stat__value stat__value--ok">{{ data?.agents.byStatus?.ONLINE ?? '—' }}</div>
        <div class="stat__sub">
          未认证
          <b :class="{ 'stat__warn': (data?.agents.byStatus?.UNAUTHENTICATED ?? 0) > 0 }">
            {{ data?.agents.byStatus?.UNAUTHENTICATED ?? 0 }}
          </b>
          台
        </div>
      </div>
      <div class="stat">
        <div class="stat__label">今日任务</div>
        <div class="stat__value">{{ data?.tasks.today ?? '—' }}</div>
        <div class="stat__sub">执行中 {{ data?.tasks.running ?? 0 }}</div>
      </div>
      <div class="stat stat--link" @click="$router.push('/wechat')">
        <div class="stat__label">
          微信连接
          <el-icon class="stat__go"><ArrowRight /></el-icon>
        </div>
        <div class="stat__value stat__value--sm" :class="channelCls">{{ channelText }}</div>
        <div class="stat__sub">
          今日收 {{ data?.channels.inboundToday ?? 0 }} · 发 {{ data?.channels.outboundToday ?? 0 }}
        </div>
      </div>
    </div>

    <el-row :gutter="16">
      <el-col :md="12">
        <el-card shadow="never">
          <template #header>
            <div class="card-head">
              <span>待办</span>
              <el-button text size="small" @click="$router.push('/monitor')">
                运行监控
                <el-icon><ArrowRight /></el-icon>
              </el-button>
            </div>
          </template>
          <div class="kv">
            <span>待审审批</span>
            <b :class="{ 'is-danger': (data?.approvals.pending ?? 0) > 0 }">
              {{ data?.approvals.pending ?? 0 }}
            </b>
          </div>
          <div class="kv">
            <span>其中高风险</span>
            <b :class="{ 'is-danger': (data?.approvals.critical ?? 0) > 0 }">
              {{ data?.approvals.critical ?? 0 }}
            </b>
          </div>
          <div class="kv">
            <span>未回复的微信</span>
            <b :class="{ 'is-danger': (data?.channels.unansweredToday ?? 0) > 0 }">
              {{ data?.channels.unansweredToday ?? 0 }}
            </b>
          </div>
          <div class="kv">
            <span>记忆条数</span>
            <span class="kv__plain">
              {{ data?.memory.active ?? 0 }} 生效 / {{ data?.memory.archived ?? 0 }} 归档
            </span>
          </div>
        </el-card>
      </el-col>

      <el-col :md="12">
        <el-card shadow="never">
          <template #header>Agent 状态分布</template>
          <div class="status-grid">
            <div v-for="s in statusRows" :key="s.key" class="status" :class="{ 'is-zero': !s.count }">
              <span class="status__dot" :class="s.cls" />
              <span class="status__label">{{ s.label }}</span>
              <span class="status__count">{{ s.count }}</span>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="recent">
      <template #header>
        <div class="card-head">
          <span>最近任务</span>
          <el-button text size="small" @click="$router.push('/tasks')">
            全部任务
            <el-icon><ArrowRight /></el-icon>
          </el-button>
        </div>
      </template>
      <el-table :data="data?.tasks.recent ?? []" size="small" empty-text="还没有任务">
        <el-table-column prop="task_no" label="编号" width="118">
          <template #default="{ row }">
            <span class="mono">{{ row.task_no }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="title" label="标题" min-width="240" show-overflow-tooltip />
        <el-table-column label="状态" width="96">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small" effect="light">
              {{ statusText(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="错误" min-width="180">
          <template #default="{ row }">
            <!--
              以前这里直接渲染 row.error_message 全文：一屏只能放两行任务，
              因为 Maven 的整段报错把行高撑到 200px。现在只取第一行摘要，
              全文放 popover —— 摘要够判断"是什么类别的错"，需要细节再展开。
            -->
            <el-popover
              v-if="row.error_message"
              placement="top-start"
              :width="520"
              trigger="hover"
            >
              <template #reference>
                <span class="err">{{ errSummary(row.error_message) }}</span>
              </template>
              <pre class="err__full">{{ row.error_message }}</pre>
            </el-popover>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="72" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$router.push(`/tasks/${row.task_no}`)">
              详情
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <div class="tip">
      指标全部来自后端真实接口 <code>GET /api/monitor/overview</code>，不填假数据。
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowRight } from '@element-plus/icons-vue'
import {
  getOverview,
  getSelfCheck,
  type Alert,
  type Overview,
  type SelfCheckReport
} from '@/api/monitor'

const data = ref<Overview | null>(null)
const loading = ref(false)
/** 自检结果。为 null 表示还没查过（不显示任何横幅，避免闪一下"一切正常"） */
const check = ref<SelfCheckReport | null>(null)
const badItems = computed(() => (check.value?.items ?? []).filter((i) => i.level === 'bad'))
const warnItems = computed(() => (check.value?.items ?? []).filter((i) => i.level === 'warn'))

const alerts = computed<Alert[]>(() => data.value?.alerts ?? [])

const channelText = computed(() => {
  if (!data.value) return '—'
  const c = data.value.channels
  if (c.total === 0) return '未配置'
  return c.online > 0 ? '已连接' : '未登录'
})

const channelCls = computed(() => {
  if (!data.value) return ''
  return data.value.channels.online > 0 ? 'is-ok' : 'is-muted'
})

/** 错误摘要：取第一行，去掉 Maven 的 [ERROR] 前缀噪音，超长截断。 */
function errSummary(msg: string): string {
  const first = msg.split('\n').find((l) => l.trim()) || msg
  const clean = first.replace(/^\[ERROR\]\s*/i, '').trim()
  return clean.length > 60 ? clean.slice(0, 60) + '…' : clean
}

const STATUS_TEXT: Record<string, string> = {
  PENDING: '等待',
  ANALYZING: '分析中',
  DISPATCHING: '派发中',
  RUNNING: '执行中',
  VERIFYING: '验收中',
  SUCCESS: '成功',
  FAILED: '失败',
  CANCELLED: '已取消',
  PAUSED: '已暂停',
  NEEDS_HUMAN: '待人工'
}
function statusText(s: string): string {
  return STATUS_TEXT[s] || s
}
function statusType(s: string): 'success' | 'danger' | 'warning' | 'info' | 'primary' {
  if (s === 'SUCCESS') return 'success'
  if (s === 'FAILED') return 'danger'
  if (s === 'NEEDS_HUMAN' || s === 'VERIFYING') return 'warning'
  if (s === 'RUNNING' || s === 'DISPATCHING' || s === 'ANALYZING') return 'primary'
  return 'info'
}

const STATUS_META: Array<{ key: string; label: string; cls: string }> = [
  { key: 'ONLINE', label: '在线', cls: 'dot--success' },
  { key: 'BUSY', label: '忙碌', cls: 'dot--warning' },
  { key: 'UNAUTHENTICATED', label: '未认证', cls: 'dot--warning' },
  { key: 'INSTALLED', label: '已安装', cls: 'dot--info' },
  { key: 'CONNECTABLE', label: '可连接', cls: 'dot--info' },
  { key: 'OFFLINE', label: '离线', cls: 'dot--danger' },
  { key: 'ERROR', label: '异常', cls: 'dot--danger' },
  { key: 'NOT_INSTALLED', label: '未安装', cls: 'dot--info' }
]

const statusRows = computed(() =>
  STATUS_META.map((s) => ({ ...s, count: data.value?.agents.byStatus?.[s.key] ?? 0 }))
)

onMounted(async () => {
  loading.value = true
  try {
    data.value = await getOverview()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
  // 自检单独一个请求且不阻塞总览：它答的是"能不能干活"，跟统计数据是两回事。
  // 失败也不弹错 —— overview 已经能反映大部分问题，这里静默降级即可
  try {
    check.value = await getSelfCheck()
  } catch {
    check.value = null
  }
})
</script>

<style scoped>
.banner {
  margin-bottom: var(--space-3);
}
.banner__hint {
  margin-left: var(--space-2);
  font-size: var(--text-xs);
  opacity: 0.85;
  font-weight: 400;
}
/* 自检明细：fix 缩进一级，让"是什么问题"和"该怎么做"一眼分得开 */
.check-row {
  margin-top: 6px;
  font-size: var(--text-sm);
  line-height: 1.6;
}
.check-fix {
  padding-left: 18px;
  font-size: var(--text-xs);
  opacity: 0.9;
}

/* ------------------------------------------------------------------ 指标卡 */
.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-4);
  margin-bottom: var(--space-4);
}
@media (max-width: 1100px) {
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 620px) {
  .stats {
    grid-template-columns: 1fr;
  }
}

.stat {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
  transition: border-color 0.16s ease, transform 0.16s ease;
}
.stat--link {
  cursor: pointer;
}
.stat--link:hover {
  border-color: var(--brand-200);
  transform: translateY(-1px);
}
.stat__label {
  display: flex;
  align-items: center;
  gap: 4px;
  color: var(--ink-500);
  font-size: var(--text-sm);
}
.stat__go {
  font-size: 12px;
  opacity: 0;
  transition: opacity 0.16s ease;
}
.stat--link:hover .stat__go {
  opacity: 1;
}
.stat__value {
  font-size: var(--text-3xl);
  font-weight: 650;
  line-height: 1.15;
  color: var(--ink-900);
  margin-top: var(--space-2);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
}
.stat__value--sm {
  font-size: 22px;
  font-weight: 600;
}
.stat__value--ok.is-ok {
  color: var(--success);
}
.stat__value--sm.is-muted {
  color: var(--ink-300);
}
.stat__sub {
  margin-top: var(--space-1);
  color: var(--ink-400);
  font-size: var(--text-xs);
}
.stat__warn {
  color: var(--warning);
}

/* ------------------------------------------------------------------ 卡片内 */
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.kv {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: var(--text-sm);
  padding: 9px 0;
  color: var(--ink-600);
  border-bottom: 1px dashed var(--border);
}
.kv:last-child {
  border-bottom: none;
}
.kv b {
  font-size: var(--text-md);
  font-weight: 650;
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
}
.kv b.is-danger {
  color: var(--danger);
}
.kv__plain {
  color: var(--ink-500);
  font-size: var(--text-sm);
}

/* 状态分布：等宽网格，数字右对齐，数量为 0 的整行降级 —— 
   8 个状态里通常只有 2 个非零，不该让空的 6 个同样抢注意力。 */
.status-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-2);
}
.status {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  padding: 9px var(--space-3);
  background: var(--bg-subtle);
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
}
.status.is-zero {
  background: transparent;
  border-color: var(--border);
}
.status.is-zero .status__label,
.status.is-zero .status__count {
  color: var(--ink-400);
}
.status__label {
  flex: 1;
  font-size: var(--text-sm);
  color: var(--ink-700);
}
.status__count {
  font-weight: 650;
  font-size: var(--text-md);
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
}
.status__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex: none;
}
.dot--success {
  background: var(--success);
}
.dot--warning {
  background: var(--warning);
}
.dot--danger {
  background: var(--danger);
}
.dot--info {
  background: var(--ink-300);
}

/* ------------------------------------------------------------------ 最近任务 */
.recent {
  margin-top: var(--space-4);
}
/* 单行省略 + 悬停看全文，行高稳定在 38px 左右 */
.err {
  display: block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--danger);
  font-size: var(--text-xs);
  cursor: help;
}
.err__full {
  margin: 0;
  max-height: 320px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  line-height: 1.55;
  color: var(--ink-700);
}

.muted {
  color: var(--ink-400);
}

.tip {
  color: var(--ink-400);
  font-size: var(--text-xs);
  margin-top: var(--space-4);
}
.tip code {
  background: var(--ink-100);
  color: var(--ink-600);
  padding: 1px 6px;
  border-radius: 4px;
  font-family: var(--font-mono);
}
</style>
