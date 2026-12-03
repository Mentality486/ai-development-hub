<template>
  <div>
    <!-- 概览：先给结论，再给明细。上来就甩一张几百行的表等于什么都没说。 -->
    <div class="stat-row">
      <div class="stat" v-for="s in stats" :key="s.key" :class="s.tone">
        <div class="stat-num">{{ s.value }}</div>
        <div class="stat-label">{{ s.label }}</div>
        <div class="stat-hint">{{ s.hint }}</div>
      </div>
    </div>

    <div v-if="overview?.topDenied?.length" class="denied-box">
      <div class="db-title">
        <el-icon><WarningFilled /></el-icon>
        近 {{ overview.days }} 天被拒绝最多的操作
      </div>
      <div class="db-list">
        <span v-for="(d, i) in overview.topDenied" :key="i" class="db-item">
          <b>{{ d.v }}</b> 次 ·
          {{ d.operator || '系统' }} ·
          {{ actionLabel(d.action) }}
          <template v-if="d.targetType"> · {{ targetLabel(d.targetType) }}</template>
        </span>
      </div>
      <div class="db-hint">
        连续被拒通常意味着有人在试探边界，或者某条策略配得太严挡住了正常工作流 ——
        两种情况都该看一眼具体是哪些。
      </div>
    </div>

    <div class="bar">
      <div class="bar-left">
        <el-select v-model="action" placeholder="动作" clearable size="small" style="width: 120px" @change="reload">
          <el-option v-for="a in ACTIONS" :key="a" :label="actionLabel(a)" :value="a" />
        </el-select>
        <el-select v-model="result" placeholder="结果" clearable size="small" style="width: 110px" @change="reload">
          <el-option label="成功" value="SUCCESS" />
          <el-option label="失败" value="FAILED" />
          <el-option label="被拒绝" value="DENIED" />
        </el-select>
        <el-select v-model="targetType" placeholder="对象" clearable size="small" style="width: 130px" @change="reload">
          <el-option v-for="t in TARGETS" :key="t" :label="targetLabel(t)" :value="t" />
        </el-select>
        <el-select
          v-model="operator"
          placeholder="操作人"
          clearable
          filterable
          allow-create
          size="small"
          style="width: 140px"
          @change="reload"
        >
          <el-option v-for="o in operators" :key="o" :label="o" :value="o" />
        </el-select>
        <el-date-picker
          v-model="date"
          type="date"
          placeholder="某一天"
          value-format="YYYY-MM-DD"
          size="small"
          style="width: 150px"
          @change="reload"
        />
        <el-input
          v-model="keyword"
          placeholder="搜说明或对象标识"
          clearable
          size="small"
          style="width: 200px"
          @keyup.enter="reload"
          @clear="reload"
        />
        <el-button size="small" @click="reload">查询</el-button>
      </div>
    </div>

    <el-table :data="items" v-loading="loading" size="small" style="width: 100%">
      <el-table-column prop="createdAt" label="时间" width="172">
        <template #default="{ row }">{{ fmt(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column prop="operator" label="操作人" width="130">
        <template #default="{ row }">
          <span>{{ row.operator || '系统' }}</span>
          <el-tag v-if="row.source === 'WECHAT'" size="small" type="success" effect="plain">微信</el-tag>
          <el-tag v-else-if="row.source === 'SCHEDULER'" size="small" type="info" effect="plain">定时</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="action" label="动作" width="82">
        <template #default="{ row }">{{ actionLabel(row.action) }}</template>
      </el-table-column>
      <el-table-column prop="targetType" label="对象" width="100">
        <template #default="{ row }">
          <span>{{ targetLabel(row.targetType) }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="targetId" label="对象标识" width="150" show-overflow-tooltip />
      <el-table-column prop="summary" label="说明" min-width="220" show-overflow-tooltip />
      <el-table-column prop="result" label="结果" width="96">
        <template #default="{ row }">
          <el-tag size="small" :type="resultTone(row.result)" effect="plain">
            {{ resultLabel(row.result) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="durationMs" label="耗时" width="80">
        <template #default="{ row }">
          <span v-if="row.durationMs != null">{{ row.durationMs }}ms</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="" width="70" fixed="right">
        <template #default="{ row }">
          <el-button link size="small" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-empty v-if="!loading && !items.length" description="没有符合条件的记录" />

    <el-pagination
      v-if="total > size"
      v-model:current-page="page"
      :page-size="size"
      :total="total"
      layout="prev, pager, next, total"
      style="margin-top: 16px; justify-content: flex-end"
      @current-change="reload"
    />

    <el-drawer v-model="detailVisible" title="操作详情" size="600px">
      <template v-if="detail">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="时间">{{ fmt(detail.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="操作人">{{ detail.operator || '系统' }}</el-descriptions-item>
          <el-descriptions-item label="来源">{{ sourceLabel(detail.source) }}</el-descriptions-item>
          <el-descriptions-item label="动作">{{ actionLabel(detail.action) }}</el-descriptions-item>
          <el-descriptions-item label="对象">
            {{ targetLabel(detail.targetType) }}
            <code v-if="detail.targetId">{{ detail.targetId }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="结果">
            <el-tag size="small" :type="resultTone(detail.result)" effect="plain">
              {{ resultLabel(detail.result) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.failReason" label="失败原因">
            <span class="fail">{{ detail.failReason }}</span>
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.ip" label="IP">{{ detail.ip }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.requestId" label="请求 ID">
            <code>{{ detail.requestId }}</code>
          </el-descriptions-item>
        </el-descriptions>

        <div class="d-section">说明</div>
        <div class="d-text">{{ detail.summary || '（无）' }}</div>

        <template v-if="detail.detail">
          <div class="d-section">明细</div>
          <pre class="d-detail">{{ detail.detail }}</pre>
        </template>

        <el-alert
          v-if="detail.detail && detail.detail.includes('***')"
          type="warning"
          :closable="false"
          show-icon
          style="margin-top: 12px"
        >
          明细里出现 <code>***</code> 说明原文含疑似密钥，已按规则遮蔽。
          <b>审计照常记，但值不外露</b>。
        </el-alert>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { WarningFilled } from '@element-plus/icons-vue'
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

/**
 * 中文标签优先用后端下发的字典。
 *
 * 后端在列表与概览里都带了映射表，这样改文案只改一处 ——
 * 前端自己再维护一份 `Record<string,string>` 迟早会两边对不上，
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

function resultTone(r: string) {
  if (r === 'SUCCESS') return 'success'
  if (r === 'DENIED') return 'danger'
  return 'warning'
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
      label: '近 ' + (o?.days ?? 7) + ' 天操作',
      value: o?.total ?? 0,
      hint: '按结果分项相加得出',
      tone: ''
    },
    {
      key: 'success',
      label: '成功',
      value: success,
      hint: '',
      tone: 'ok'
    },
    {
      key: 'failed',
      label: '失败',
      value: failed,
      hint: failed > 0 ? '看明细里的失败原因' : '',
      tone: failed > 0 ? 'warn' : ''
    },
    {
      key: 'denied',
      label: '被拒绝',
      value: denied,
      hint: denied > 0 ? '被拦下的操作' : '',
      tone: denied > 0 ? 'bad' : ''
    }
  ]
})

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
  loadOverview()
  reload()
})
</script>

<style scoped>
.stat-row {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 12px;
  margin-bottom: 16px;
}
.stat {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 12px 16px;
  background: var(--bg-surface);
}
.stat.ok {
  border-left: 3px solid var(--success);
}
.stat.warn {
  border-left: 3px solid var(--warning);
}
.stat.bad {
  border-left: 3px solid var(--danger);
}
.stat-num {
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
}
.stat-label {
  font-size: 12px;
  color: var(--ink-600);
  margin-top: 2px;
}
.stat-hint {
  font-size: 11px;
  color: var(--ink-400);
  margin-top: 2px;
  min-height: 14px;
}

.denied-box {
  border: 1px solid var(--danger-bg);
  background: var(--danger-bg);
  border-radius: 6px;
  padding: 10px 14px;
  margin-bottom: 16px;
}
.db-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--danger-dark);
  display: flex;
  align-items: center;
  gap: 6px;
}
.db-list {
  margin-top: 6px;
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
}
.db-item {
  font-size: 12px;
  color: var(--ink-600);
}
.db-item b {
  color: var(--danger-dark);
}
.db-hint {
  margin-top: 6px;
  font-size: 11px;
  color: var(--ink-500);
}

.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.bar-left {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}

.muted {
  color: var(--ink-300);
}
.fail {
  color: var(--danger);
}

.d-section {
  margin: 18px 0 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--ink-900);
}
.d-text {
  font-size: 13px;
  color: var(--ink-600);
  white-space: pre-wrap;
  word-break: break-all;
}
.d-detail {
  background: var(--bg-subtle);
  border-radius: 4px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 420px;
  overflow: auto;
  margin: 0;
}
</style>
