<template>
  <div>
    <div class="bar">
      <div class="bar-left">
        <el-tag :type="pending > 0 ? 'warning' : 'info'" effect="light" round>
          待审批 {{ pending }}
        </el-tag>
        <el-radio-group v-model="filter" size="small" @change="load">
          <el-radio-button value="PENDING">只看待办</el-radio-button>
          <el-radio-button value="">全部</el-radio-button>
        </el-radio-group>
      </div>
      <el-button size="small" type="primary" @click="load">刷新</el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px">
      <template #title>这里做的事：把「危险操作一律拒绝」换成「挂起等人批」</template>
      <div class="alert-body">
        Agent 执行中遇到 <code>git push</code>、<code>mvn deploy</code>、生产库操作这类命令时，
        会在这里生成一张单并停下等你。<b>路径越界的动作不会走到这里</b> ——
        那条是硬拒绝，审批也不能突破工作区隔离。
        <br />
        单据超过 30 分钟未处理会自动过期（否则挂起的任务会把执行队列堵死）。
      </div>
    </el-alert>

    <div v-loading="loading">
      <el-empty v-if="items.length === 0" :description="filter === 'PENDING' ? '没有待审批的单子' : '还没有审批记录'" />

      <div v-for="a in items" :key="a.id" class="acard" :class="'risk-' + (a.riskLevel || 'MEDIUM').toLowerCase()">
        <div class="ac-head">
          <div class="ac-title">
            <el-tag :type="riskType(a.riskLevel)" size="small" effect="dark">
              {{ riskLabel(a.riskLevel) }}
            </el-tag>
            <el-tag size="small" effect="plain">{{ typeLabel(a.requestType) }}</el-tag>
            <span class="ac-no">{{ a.approvalNo }}</span>
            <span class="ac-name">{{ a.title }}</span>
          </div>
          <div class="ac-status">
            <el-tag :type="statusType(a.status)" size="small">{{ labels[a.approvalNo] || a.status }}</el-tag>
          </div>
        </div>

        <div class="ac-meta">
          <span v-if="a.taskNo">任务 <code>{{ a.taskNo }}</code></span>
          <span v-if="a.requester">发起 <code>{{ a.requester }}</code></span>
          <span>创建 {{ a.createdAt }}</span>
          <span v-if="a.status === 'PENDING' && a.expireAt" class="warn">
            {{ expireHint(a.expireAt) }}
          </span>
          <span v-if="a.decidedBy">处理人 <code>{{ a.decidedBy }}</code></span>
          <span v-if="a.decidedAt">{{ a.decidedAt }}</span>
        </div>

        <pre v-if="a.detail" class="ac-detail">{{ a.detail }}</pre>

        <div v-if="a.matchedRule" class="ac-rule">
          命中规则：<code>{{ a.matchedRule }}</code>
        </div>

        <div v-if="a.decisionNote" class="ac-note">审批附言：{{ a.decisionNote }}</div>

        <div v-if="a.status === 'PENDING'" class="ac-actions">
          <el-button size="small" type="success" :loading="acting === a.id" @click="onApprove(a)">
            批准
          </el-button>
          <el-button size="small" type="danger" :loading="acting === a.id" @click="onReject(a)">
            驳回
          </el-button>
          <el-button link size="small" @click="onShowHistory(a)">操作记录</el-button>
        </div>
        <div v-else class="ac-actions">
          <el-button link size="small" @click="onShowHistory(a)">操作记录</el-button>
        </div>
      </div>
    </div>

    <el-drawer v-model="histDrawer" :title="`操作记录 · ${histTitle}`" size="520px">
      <el-empty v-if="actions.length === 0" description="没有记录" />
      <el-timeline v-else>
        <el-timeline-item
          v-for="act in actions"
          :key="act.id"
          :timestamp="act.createdAt"
          :type="actionType(act.action)"
        >
          <div class="tl-title">{{ actionLabel(act.action) }}</div>
          <div class="tl-op">操作人：{{ act.operator || 'SYSTEM' }}</div>
          <div v-if="act.note" class="tl-note">{{ act.note }}</div>
          <div v-if="act.fromStatus && act.toStatus" class="tiny muted">
            {{ act.fromStatus }} → {{ act.toStatus }}
          </div>
        </el-timeline-item>
      </el-timeline>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listApprovals, approveApproval, rejectApproval, getApproval,
  type Approval, type ApprovalAction
} from '@/api/approval'

const items = ref<Approval[]>([])
const labels = ref<Record<string, string>>({})
const pending = ref(0)
const loading = ref(false)
const acting = ref<number | null>(null)
const filter = ref('PENDING')
const histDrawer = ref(false)
const histTitle = ref('')
const actions = ref<ApprovalAction[]>([])

async function load() {
  loading.value = true
  try {
    const r = await listApprovals(filter.value || undefined)
    items.value = r.items
    labels.value = r.statusLabels
    pending.value = r.pendingCount
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onApprove(a: Approval) {
  // 高危单必须让人再看一眼命令原文 —— 点错一下就把生产库改了是不可接受的
  const needConfirm = a.riskLevel === 'HIGH' || a.riskLevel === 'CRITICAL'
  if (needConfirm) {
    try {
      await ElMessageBox.prompt(
        `这是${riskLabel(a.riskLevel)}操作，批准后会立即执行：\n\n${a.title}\n\n` +
          `如果确认，请在下面输入「批准」两个字再提交。`,
        '二次确认',
        {
          type: 'warning',
          confirmButtonText: '确认批准',
          cancelButtonText: '取消',
          inputPattern: /^批准$/,
          inputErrorMessage: '请原样输入「批准」'
        }
      )
    } catch {
      return
    }
  }
  acting.value = a.id
  try {
    await approveApproval(a.id)
    ElMessage.success('已批准')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    acting.value = null
  }
}

async function onReject(a: Approval) {
  let note = ''
  try {
    const r = await ElMessageBox.prompt(
      `驳回 ${a.approvalNo}？\n\n建议写一句原因，Agent 会把这句话当作"为什么不行"。`,
      '驳回',
      {
        type: 'warning',
        confirmButtonText: '驳回',
        cancelButtonText: '取消',
        inputPlaceholder: '可空，例如：这个分支还没通过测试'
      }
    )
    note = r.value || ''
  } catch {
    return
  }
  acting.value = a.id
  try {
    await rejectApproval(a.id, note)
    ElMessage.success('已驳回')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    acting.value = null
  }
}

async function onShowHistory(a: Approval) {
  histTitle.value = a.approvalNo
  histDrawer.value = true
  try {
    const d = await getApproval(a.id)
    actions.value = d.actions
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

const riskLabelMap: Record<string, string> = {
  LOW: '低',
  MEDIUM: '中',
  HIGH: '高',
  CRITICAL: '极高'
}
function riskLabel(l: string) {
  return riskLabelMap[l] ?? l
}
function riskType(l: string) {
  if (l === 'CRITICAL') return 'danger'
  if (l === 'HIGH') return 'warning'
  if (l === 'LOW') return 'info'
  return 'primary'
}

const typeLabelMap: Record<string, string> = {
  DANGEROUS_COMMAND: '危险命令',
  PUSH: 'Push',
  MERGE_MAIN: '合并主分支',
  DEPLOY: '部署',
  DB_WRITE: '数据库写',
  FILE_DELETE: '删文件',
  OTHER: '其他'
}
function typeLabel(t: string) {
  return typeLabelMap[t] ?? t
}

function statusType(s: string) {
  if (s === 'PENDING') return 'warning'
  if (s === 'APPROVED') return 'success'
  if (s === 'REJECTED') return 'danger'
  return 'info'
}

const actionLabelMap: Record<string, string> = {
  APPROVE: '批准',
  REJECT: '驳回',
  EXPIRE: '自动过期',
  CANCEL: '撤销'
}
function actionLabel(a: string) {
  return actionLabelMap[a] ?? a
}
function actionType(a: string) {
  if (a === 'APPROVE') return 'success'
  if (a === 'REJECT') return 'danger'
  if (a === 'EXPIRE') return 'warning'
  return 'info'
}

/** 剩余时间的口语化提示。快到点时用红色。 */
const expireHintText = computed(() => (v: string) => {
  const ms = new Date(v).getTime() - Date.now()
  if (ms <= 0) return '已过期，等待自动清理'
  const min = Math.round(ms / 60000)
  return min <= 5 ? `还剩 ${min} 分钟` : `还剩 ${min} 分钟`
})
function expireHint(v: string) {
  return '⏱ ' + expireHintText.value(v)
}

onMounted(load)
</script>

<style scoped>
.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 14px;
}
.bar-left {
  display: flex;
  align-items: center;
  gap: 12px;
}
.alert-body {
  font-size: 12px;
  line-height: 1.8;
}
.acard {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-left-width: 4px;
  border-radius: 8px;
  padding: 14px 16px;
  margin-bottom: 12px;
}
.acard.risk-critical {
  border-left-color: var(--danger);
}
.acard.risk-high {
  border-left-color: var(--warning);
}
.acard.risk-medium {
  border-left-color: var(--brand-500);
}
.acard.risk-low {
  border-left-color: var(--ink-500);
}
.ac-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.ac-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ac-no {
  font-family: monospace;
  color: var(--ink-500);
  font-size: 12px;
}
.ac-name {
  font-weight: 600;
  font-size: 14px;
}
.ac-meta {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  margin-top: 10px;
  font-size: 12px;
  color: var(--ink-500);
}
.ac-meta .warn {
  color: var(--warning);
}
.ac-detail {
  margin-top: 10px;
  padding: 10px 12px;
  background: var(--bg-subtle);
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 220px;
  overflow: auto;
}
.ac-rule {
  margin-top: 8px;
  font-size: 12px;
  color: var(--warning);
}
.ac-note {
  margin-top: 8px;
  font-size: 12px;
  color: var(--ink-600);
}
.ac-actions {
  margin-top: 12px;
  display: flex;
  gap: 8px;
  align-items: center;
}
.tl-title {
  font-weight: 600;
  font-size: 13px;
}
.tl-op {
  font-size: 12px;
  color: var(--ink-500);
}
.tl-note {
  font-size: 12px;
  color: var(--ink-600);
  margin-top: 4px;
}
.tiny {
  font-size: 12px;
}
.muted {
  color: var(--ink-500);
}
</style>
