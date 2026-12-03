<template>
  <div class="page">
    <!-- 概览：先给结论，再给明细。上来就甩一张几百行的表等于什么都没说。 -->
    <section class="stats">
      <div v-for="s in stats" :key="s.key" class="stat" :class="s.tone">
        <div class="stat__label">{{ s.label }}</div>
        <div class="stat__value">{{ s.value }}</div>
        <div class="stat__hint">{{ s.hint }}</div>
      </div>
    </section>

    <section v-if="overview?.topDenied?.length" class="denied">
      <div class="denied__head">
        <el-icon><WarningFilled /></el-icon>
        <span>近 {{ overview.days }} 天被拒绝最多的操作</span>
      </div>
      <div class="denied__list">
        <span v-for="(d, i) in overview.topDenied" :key="i" class="denied__item">
          <b>{{ d.v }}</b> 次 · {{ d.operator || '系统' }} · {{ actionLabel(d.action) }}
          <template v-if="d.targetType"> · {{ targetLabel(d.targetType) }}</template>
        </span>
      </div>
      <div class="denied__hint">
        连续被拒通常意味着有人在试探边界，或者某条策略配得太严挡住了正常工作流 —— 两种情况都该看一眼具体是哪些。
      </div>
    </section>

    <!--
      筛选区改两行：第一行是三个下拉 + 日期（都是"从哪儿筛"），
      第二行是关键词 + 计数。原来六个控件挤一行，1600px 下也紧，1050px 就换行成两截。
    -->
    <section class="filters">
      <div class="filters__row">
        <el-select v-model="action" placeholder="全部动作" clearable size="small" style="width: 128px" @change="onFilter">
          <el-option v-for="a in ACTIONS" :key="a" :label="actionLabel(a)" :value="a" />
        </el-select>
        <el-select v-model="result" placeholder="全部结果" clearable size="small" style="width: 118px" @change="onFilter">
          <el-option label="成功" value="SUCCESS" />
          <el-option label="失败" value="FAILED" />
          <el-option label="被拒绝" value="DENIED" />
        </el-select>
        <el-select v-model="targetType" placeholder="全部对象" clearable size="small" style="width: 128px" @change="onFilter">
          <el-option v-for="t in TARGETS" :key="t" :label="targetLabel(t)" :value="t" />
        </el-select>
        <el-select
          v-model="operator"
          placeholder="全部操作人"
          clearable
          filterable
          allow-create
          size="small"
          style="width: 148px"
          @change="onFilter"
        >
          <el-option v-for="o in operators" :key="o" :label="o" :value="o" />
        </el-select>
        <el-date-picker
          v-model="date"
          type="date"
          placeholder="某一天"
          value-format="YYYY-MM-DD"
          size="small"
          style="width: 146px"
          @change="onFilter"
        />
        <el-button v-if="hasFilter" size="small" text @click="resetFilters">清空筛选</el-button>
      </div>
      <div class="filters__row">
        <el-input
          v-model="keyword"
          placeholder="搜说明或对象标识"
          clearable
          size="small"
          class="filters__search"
          @keyup.enter="onFilter"
          @clear="onFilter"
        >
          <template #prefix><el-icon><Search /></el-icon></template>
        </el-input>
        <span class="filters__count">{{ total }} 条记录</span>
      </div>
    </section>

    <el-table :data="items" v-loading="loading" size="small" style="width: 100%">
      <el-table-column prop="createdAt" label="时间" width="168">
        <template #default="{ row }"><span class="num">{{ fmt(row.createdAt) }}</span></template>
      </el-table-column>
      <el-table-column prop="operator" label="操作人" width="150">
        <template #default="{ row }">
          <span class="who">
            <span>{{ row.operator || '系统' }}</span>
            <span v-if="row.source === 'WECHAT'" class="mini mini--wx">微信</span>
            <span v-else-if="row.source === 'SCHEDULER'" class="mini">定时</span>
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="action" label="动作" width="86">
        <template #default="{ row }">{{ actionLabel(row.action) }}</template>
      </el-table-column>
      <el-table-column prop="targetType" label="对象" width="90">
        <template #default="{ row }">{{ targetLabel(row.targetType) }}</template>
      </el-table-column>
      <el-table-column prop="targetId" label="对象标识" width="150" show-overflow-tooltip>
        <template #default="{ row }">
          <code v-if="row.targetId" class="mono">{{ row.targetId }}</code>
          <span v-else class="dash">—</span>
        </template>
      </el-table-column>
      <el-table-column prop="summary" label="说明" min-width="240" show-overflow-tooltip />
      <el-table-column prop="result" label="结果" width="90">
        <template #default="{ row }">
          <span class="res" :class="'res--' + (row.result || '').toLowerCase()">
            {{ resultLabel(row.result) }}
          </span>
        </template>
      </el-table-column>
      <!-- 大量记录没有耗时，给个固定宽 + 浅灰破折号，别让空值抢视线 -->
      <el-table-column prop="durationMs" label="耗时" width="76" align="right">
        <template #default="{ row }">
          <span v-if="row.durationMs != null" class="num">{{ row.durationMs }}ms</span>
          <span v-else class="dash">—</span>
        </template>
      </el-table-column>
      <el-table-column label="" width="60" fixed="right">
        <template #default="{ row }">
          <el-button link size="small" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <div class="blank">
          <div class="blank__title">{{ hasFilter ? '没有符合条件的记录' : '还没有操作记录' }}</div>
          <div class="blank__desc">
            {{ hasFilter ? '换个条件试试，或清空筛选看全部。' : '系统里每一次有副作用的动作都会记在这里。' }}
          </div>
        </div>
      </template>
    </el-table>

    <div class="pager" v-if="total > size">
      <el-pagination
        v-model:current-page="page"
        :page-size="size"
        :total="total"
        layout="prev, pager, next"
        background
        small
        @current-change="reload"
      />
    </div>

    <el-drawer v-model="detailVisible" title="操作详情" size="600px">
      <template v-if="detail">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="时间">{{ fmt(detail.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="操作人">{{ detail.operator || '系统' }}</el-descriptions-item>
          <el-descriptions-item label="来源">{{ sourceLabel(detail.source) }}</el-descriptions-item>
          <el-descriptions-item label="动作">{{ actionLabel(detail.action) }}</el-descriptions-item>
          <el-descriptions-item label="对象">
            {{ targetLabel(detail.targetType) }}
            <code v-if="detail.targetId" class="mono">{{ detail.targetId }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="结果">
            <span class="res" :class="'res--' + (detail.result || '').toLowerCase()">
              {{ resultLabel(detail.result) }}
            </span>
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.failReason" label="失败原因">
            <span class="fail">{{ detail.failReason }}</span>
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.ip" label="IP">{{ detail.ip }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.requestId" label="请求 ID">
            <code class="mono">{{ detail.requestId }}</code>
          </el-descriptions-item>
        </el-descriptions>

        <div class="d-section">说明</div>
        <div class="d-text">{{ detail.summary || '（无）' }}</div>

        <template v-if="detail.detail">
          <div class="d-section">明细</div>
          <pre class="d-detail">{{ detail.detail }}</pre>
        </template>

        <div v-if="detail.detail && detail.detail.includes('***')" class="d-mask">
          明细里出现 <code>***</code> 说明原文含疑似密钥，已按规则遮蔽。<b>审计照常记，但值不外露</b>。
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Search, WarningFilled } from '@element-plus/icons-vue'
import {
  auditOverview,
  getAudit,
  listAudit,
  type AuditAction,
  type AuditLog,
  type AuditOverview,
  type AuditResult,
  type AuditTargetType
} from '@/api/audit'

const ACTIONS: AuditAction[] = [
  'CREATE', 'UPDATE', 'DELETE', 'EXECUTE',
  'APPROVE', 'REJECT', 'CANCEL', 'RETRY',
  'LOGIN', 'LOGOUT', 'EXPORT'
]
const TARGETS: AuditTargetType[] = [
  'TASK', 'AGENT', 'PROJECT', 'CHANNEL', 'MEMORY',
  'APPROVAL', 'PROVIDER', 'IDENTITY', 'USER', 'RUNTIME'
]

const loading = ref(false)
const items = ref<AuditLog[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const operators = ref<string[]>([])

const action = ref<AuditAction | ''>('')
const result = ref<AuditResult | ''>('')
const targetType = ref<AuditTargetType | ''>('')
const operator = ref('')
const date = ref('')
const keyword = ref('')

const overview = ref<AuditOverview | null>(null)

const hasFilter = computed(
  () => !!(action.value || result.value || targetType.value || operator.value || date.value || keyword.value)
)

/**
 * 中文标签优先用后端下发的字典。
 *
 * 后端在列表与概览里都带了映射表，这样改文案只改一处 ——
 * 前端自己再维护一份 Record<string,string> 迟早会两边对不上，
 * 出现"列表写新建、详情写创建"这种没必要的困惑。
 */
const actionLabels = ref<Record<string, string>>({})
const targetLabels = ref<Record<string, string>>({})
const resultLabels = ref<Record<string, string>>({})

function actionLabel(a?: string | null) {
  if (!a) return '—'
  return actionLabels.value[a] || a
}
function targetLabel(t?: string | null) {
  if (!t) return '—'
  return targetLabels.value[t] || t
}
function resultLabel(r?: string | null) {
  if (!r) return '—'
  return resultLabels.value[r] || r
}

const SOURCE_LABELS: Record<string, string> = {
  WEB: '后台操作',
  API: '接口调用',
  WECHAT: '微信',
  SYSTEM: '系统',
  SCHEDULER: '定时任务'
}
function sourceLabel(s?: string | null) {
  if (!s) return '—'
  return SOURCE_LABELS[s] || s
}

function fmt(v?: string | null) {
  if (!v) return '—'
  return v.replace('T', ' ').slice(0, 19)
}

const stats = computed(() => {
  const o = overview.value
  const b = o?.byResult || {}
  const success = b.SUCCESS || 0
  const failed = b.FAILED || 0
  const denied = b.DENIED || 0
  return [
    {
      key: 'total',
      label: `近 ${o?.days ?? 7} 天操作`,
      value: o?.total ?? 0,
      hint: '按结果分项相加得出',
      tone: ''
    },
    {
      key: 'success',
      label: '成功',
      value: success,
      hint: o?.total ? `占 ${Math.round((success / Math.max(o.total, 1)) * 100)}%` : '',
      tone: 'ok'
    },
    {
      key: 'failed',
      label: '失败',
      value: failed,
      hint: failed > 0 ? '看明细里的失败原因' : '没有失败',
      tone: failed > 0 ? 'warn' : ''
    },
    {
      key: 'denied',
      label: '被拒绝',
      value: denied,
      hint: denied > 0 ? '被拦下的操作' : '没有越权尝试',
      tone: denied > 0 ? 'bad' : ''
    }
  ]
})

function onFilter() {
  page.value = 1
  void reload()
}

function resetFilters() {
  action.value = ''
  result.value = ''
  targetType.value = ''
  operator.value = ''
  date.value = ''
  keyword.value = ''
  onFilter()
}

async function reload() {
  loading.value = true
  try {
    const r = await listAudit({
      action: action.value || undefined,
      result: result.value || undefined,
      targetType: targetType.value || undefined,
      operator: operator.value || undefined,
      date: date.value || undefined,
      keyword: keyword.value || undefined,
      page: page.value,
      size: size.value
    })
    items.value = r.items || []
    total.value = r.total || 0
    operators.value = r.operators || []
    actionLabels.value = r.actionLabels || {}
    targetLabels.value = r.targetLabels || {}
    resultLabels.value = r.resultLabels || {}
  } finally {
    loading.value = false
  }
}

async function loadOverview() {
  try {
    const o = await auditOverview(7)
    overview.value = o
    // 概览也带一份标签，列表接口失败时表格仍能显示中文
    if (o.actionLabels) actionLabels.value = { ...actionLabels.value, ...o.actionLabels }
    if (o.targetLabels) targetLabels.value = { ...targetLabels.value, ...o.targetLabels }
    if (o.resultLabels) resultLabels.value = { ...resultLabels.value, ...o.resultLabels }
  } catch {
    // 概览失败不影响列表
  }
}

const detailVisible = ref(false)
const detail = ref<AuditLog | null>(null)

async function openDetail(row: AuditLog) {
  detailVisible.value = true
  detail.value = row
  try {
    // 列表不带 detail 全文（可能很长），展开时才取
    detail.value = await getAudit(row.id)
  } catch {
    // 取失败就继续显示列表里那份概要
  }
}

onMounted(() => {
  void loadOverview()
  void reload()
})
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 概览卡 */
.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-3);
}
.stat {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4);
}
.stat.ok {
  border-top: 2px solid var(--success);
}
.stat.warn {
  border-top: 2px solid var(--warning);
}
.stat.bad {
  border-top: 2px solid var(--danger);
}
.stat__label {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.stat__value {
  font-size: var(--text-2xl);
  font-weight: 650;
  color: var(--ink-900);
  line-height: 1.3;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
}
.stat__hint {
  font-size: 11px;
  color: var(--ink-400);
  min-height: 15px;
}

/* ------------------------------------------------------------------ 被拒提示 */
.denied {
  background: var(--danger-bg);
  border: 1px solid #f7d2d2;
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4);
}
.denied__head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--danger-dark);
}
.denied__list {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin-top: 6px;
}
.denied__item {
  font-size: var(--text-xs);
  color: var(--ink-600);
}
.denied__item b {
  color: var(--danger-dark);
  font-variant-numeric: tabular-nums;
}
.denied__hint {
  margin-top: 6px;
  font-size: 11px;
  color: var(--ink-500);
  line-height: 1.6;
}

/* ------------------------------------------------------------------ 筛选 */
.filters {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.filters__row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.filters__search {
  width: 260px;
}
.filters__count {
  font-size: var(--text-xs);
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 表格内 */
.num {
  font-variant-numeric: tabular-nums;
  font-size: var(--text-xs);
  color: var(--ink-600);
}
.dash {
  color: var(--ink-300);
}
.who {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
/* 来源标记用极小的方块字，不用 el-tag —— 一列里堆两三个 tag 会显得比数据还重 */
.mini {
  font-size: 10px;
  line-height: 15px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-500);
}
.mini--wx {
  background: var(--success-bg);
  color: var(--success-dark);
}
.res {
  font-size: var(--text-xs);
  font-weight: 600;
}
.res--success {
  color: var(--success-dark);
}
.res--failed {
  color: var(--warning-dark);
}
.res--denied {
  color: var(--danger-dark);
}

.blank {
  padding: var(--space-8) var(--space-4);
  text-align: center;
}
.blank__title {
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-700);
}
.blank__desc {
  margin-top: 4px;
  font-size: var(--text-sm);
  color: var(--ink-500);
}

.pager {
  display: flex;
  justify-content: flex-end;
}

/* ------------------------------------------------------------------ 抽屉 */
.fail {
  color: var(--danger);
}
.d-section {
  margin: var(--space-4) 0 6px;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-900);
}
.d-text {
  font-size: var(--text-sm);
  color: var(--ink-600);
  white-space: pre-wrap;
  word-break: break-all;
}
.d-detail {
  background: var(--ink-50);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: var(--space-3);
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-700);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 420px;
  overflow: auto;
  margin: 0;
}
.d-mask {
  margin-top: var(--space-3);
  padding: var(--space-2) var(--space-3);
  background: var(--warning-bg);
  border: 1px solid #f6e0b8;
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--warning-dark);
}

@media (max-width: 1100px) {
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
