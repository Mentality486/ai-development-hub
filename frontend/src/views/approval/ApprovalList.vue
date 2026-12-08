<template>
  <div class="page">
    <!--
      顶部工具条：待办数 + 筛选 + 刷新。
      原来这里挂了一条通栏 el-alert 讲「挂起等人批」的原理，占掉 90px 首屏高度，
      而真正要看的是单子本身。原理挪到右上角「说明」里，需要时再展开。
    -->
    <div class="toolbar">
      <div class="toolbar__left">
        <button class="chip" :class="{ 'is-active': filter === 'PENDING' }" @click="setFilter('PENDING')">
          待办
          <b v-if="pending > 0">{{ pending }}</b>
        </button>
        <button class="chip" :class="{ 'is-active': filter === '' }" @click="setFilter('')">全部</button>
        <span class="toolbar__hint">
          {{ filter === 'PENDING' ? '只显示等着你点头的单子' : '含已批准、已驳回与已过期' }}
        </span>
      </div>
      <div class="toolbar__right">
        <el-button size="small" text @click="helpOpen = !helpOpen">
          {{ helpOpen ? '收起说明' : '这是什么' }}
        </el-button>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
    </div>

    <div v-if="helpOpen" class="help">
      只有<b>改完代码、已经验收通过</b>之后的那几步才会停在这里：推分支、部署、写生产库，
      以及删掉没提交的东西。改代码、装依赖、起容器、合并回项目分支这些直接做，不打扰你。
      <b>路径越界的动作不会走到这里</b> —— 那是硬拒绝，审批也突破不了工作区隔离。
      一次执行最多只出一张单，后续同类请求会并进去；单据超过 30 分钟未处理会自动过期。
    </div>

    <div v-loading="loading" class="list">
      <!-- 空状态自己画：el-empty 的默认大图在一屏能放 3 张单的地方太占位 -->
      <div v-if="!loading && items.length === 0" class="blank">
        <div class="blank__mark">{{ filter === 'PENDING' ? '✓' : '·' }}</div>
        <div class="blank__title">
          {{ filter === 'PENDING' ? '没有待审批的单子' : '还没有审批记录' }}
        </div>
        <div class="blank__desc">
          {{ filter === 'PENDING'
            ? 'Agent 遇到需要授权的动作时，会自己在这里排队等你。'
            : '等 Agent 第一次请求危险操作，这里就会有记录。' }}
        </div>
      </div>

      <article
        v-for="a in items"
        :key="a.id"
        class="card"
        :class="'risk-' + (a.riskLevel || 'MEDIUM').toLowerCase()"
      >
        <header class="card__head">
          <div class="card__tags">
            <span class="risk" :class="'risk--' + (a.riskLevel || 'MEDIUM').toLowerCase()">
              {{ riskLabel(a.riskLevel) }}
            </span>
            <span class="kind">{{ typeLabel(a.requestType) }}</span>
          </div>
          <div class="card__status">
            <span class="state" :class="'state--' + (a.status || '').toLowerCase()">
              {{ labels[a.approvalNo] || a.status }}
            </span>
          </div>
        </header>

        <h3 class="card__title">{{ a.title }}</h3>

        <div class="card__meta">
          <span v-if="a.taskNo">任务 <code>{{ a.taskNo }}</code></span>
          <span v-if="a.requester">发起 <code>{{ a.requester }}</code></span>
          <span>{{ a.createdAt }}</span>
          <span v-if="a.decidedBy">处理人 <code>{{ a.decidedBy }}</code></span>
          <span v-if="a.decidedAt">{{ a.decidedAt }}</span>
        </div>

        <pre v-if="a.detail" class="card__detail">{{ a.detail }}</pre>

        <div v-if="a.matchedRule" class="card__rule">
          命中规则 <code>{{ a.matchedRule }}</code>
        </div>

        <div v-if="a.decisionNote" class="card__note">审批附言：{{ a.decisionNote }}</div>

        <footer class="card__foot">
          <div class="card__expire" v-if="a.status === 'PENDING' && a.expireAt">
            <span class="dot" :class="{ 'is-urgent': isUrgent(a.expireAt) }"></span>
            {{ expireHint(a.expireAt) }}
          </div>
          <div class="card__actions">
            <template v-if="a.status === 'PENDING'">
              <el-button size="small" @click="onShowHistory(a)">操作记录</el-button>
              <el-button size="small" type="danger" plain :loading="acting === a.id" @click="onReject(a)">
                驳回
              </el-button>
              <el-button size="small" type="primary" :loading="acting === a.id" @click="onApprove(a)">
                批准
              </el-button>
            </template>
            <el-button v-else size="small" text @click="onShowHistory(a)">操作记录</el-button>
          </div>
        </footer>
      </article>
    </div>

    <el-drawer v-model="histDrawer" :title="`操作记录 · ${histTitle}`" size="520px">
      <div v-if="actions.length === 0" class="blank blank--drawer">
        <div class="blank__mark">·</div>
        <div class="blank__title">这张单还没有操作记录</div>
        <div class="blank__desc">批准、驳回、过期都会在这里留下一条，带时间和操作人。</div>
      </div>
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
          <div v-if="act.fromStatus && act.toStatus" class="tl-move">
            {{ act.fromStatus }} → {{ act.toStatus }}
          </div>
        </el-timeline-item>
      </el-timeline>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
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
const filter = ref<'PENDING' | ''>('PENDING')
const helpOpen = ref(false)
const histDrawer = ref(false)
const histTitle = ref('')
const actions = ref<ApprovalAction[]>([])

function setFilter(v: 'PENDING' | '') {
  if (filter.value === v) return
  filter.value = v
  void load()
}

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
  // 高危单必须让人再打一遍字 —— 点错一下就把生产库改了是不可接受的。
  // "点确定"太轻，打字的过程才是真正读了一遍命令。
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
    ElMessage.success('已批准，Agent 会继续往下走')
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
      `驳回 ${a.approvalNo}？\n\n建议写一句原因，Agent 会把这句话当作「为什么不行」。`,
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
  LOW: '低危',
  MEDIUM: '中危',
  HIGH: '高危',
  CRITICAL: '极高危'
}
function riskLabel(l: string) {
  return riskLabelMap[l] ?? l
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

/** 剩 5 分钟以内标红 —— 挂在快过期的单上最容易白等一轮。 */
function remainingMin(v: string): number {
  return Math.round((new Date(v).getTime() - Date.now()) / 60000)
}
function isUrgent(v: string): boolean {
  return remainingMin(v) <= 5
}
function expireHint(v: string): string {
  const min = remainingMin(v)
  if (min <= 0) return '已过期，等待自动清理'
  return `${min} 分钟后自动过期`
}

onMounted(load)
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 工具条 */
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}
.toolbar__left {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.toolbar__right {
  display: flex;
  align-items: center;
  gap: var(--space-1);
}
.toolbar__hint {
  font-size: var(--text-xs);
  color: var(--ink-400);
  margin-left: var(--space-1);
}

/* 用真 button：el-radio-button 在这里会带上 EP 的整组描边，和右侧按钮不成一套 */
.chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
  background: var(--bg-surface);
  color: var(--ink-600);
  font-size: var(--text-sm);
  font-family: inherit;
  cursor: pointer;
  transition: all 0.16s ease;
}
.chip:hover {
  border-color: var(--border-strong);
  color: var(--ink-900);
}
.chip.is-active {
  background: var(--brand-50);
  border-color: var(--brand-200);
  color: var(--brand-600);
  font-weight: 600;
}
.chip b {
  font-variant-numeric: tabular-nums;
  padding: 0 5px;
  border-radius: var(--radius-full);
  background: var(--warning);
  color: var(--bg-surface);
  font-size: 11px;
  line-height: 16px;
}

/* ------------------------------------------------------------------ 说明（按需展开） */
.help {
  padding: var(--space-3) var(--space-4);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  font-size: var(--text-sm);
  line-height: 1.8;
  color: var(--ink-600);
}
.help code {
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  padding: 1px 4px;
  background: var(--ink-100);
  border-radius: 4px;
}

/* ------------------------------------------------------------------ 空状态 */
.blank {
  padding: var(--space-10) var(--space-4);
  text-align: center;
}
.blank__mark {
  width: 42px;
  height: 42px;
  margin: 0 auto var(--space-3);
  border-radius: var(--radius-full);
  background: var(--success-bg);
  color: var(--success);
  font-size: 20px;
  line-height: 42px;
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
/* 抽屉里的空态：抽屉本身就是 520px 窄栏，用页面的 40px 上下留白会顶到一半高度 */
.blank--drawer {
  padding: var(--space-8) var(--space-4);
}
.blank--drawer .blank__mark {
  width: 34px;
  height: 34px;
  line-height: 34px;
  font-size: 16px;
  background: var(--ink-100);
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 单据卡 */
.list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.card {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
  /* 风险等级用左侧竖条表达，比全边框染色克制，一屏多张也不吵 */
  border-left: 3px solid var(--ink-300);
  transition: border-color 0.16s ease;
}
.card:hover {
  border-color: var(--border-strong);
  border-left-color: inherit;
}
.card.risk-critical {
  border-left-color: var(--danger);
}
.card.risk-high {
  border-left-color: var(--warning);
}
.card.risk-medium {
  border-left-color: var(--brand-500);
}
.card.risk-low {
  border-left-color: var(--ink-400);
}

.card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.card__tags {
  display: flex;
  align-items: center;
  gap: 6px;
}
.risk {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: var(--radius-full);
}
.risk--critical {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.risk--high {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.risk--medium {
  background: var(--brand-50);
  color: var(--brand-600);
}
.risk--low {
  background: var(--ink-100);
  color: var(--ink-600);
}
.kind {
  font-size: var(--text-xs);
  color: var(--ink-500);
  padding: 1px 7px;
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
}
.state {
  font-size: var(--text-xs);
  font-weight: 600;
}
.state--pending {
  color: var(--warning-dark);
}
.state--approved {
  color: var(--success-dark);
}
.state--rejected {
  color: var(--danger-dark);
}
.state--expired {
  color: var(--ink-500);
}

.card__title {
  margin: var(--space-2) 0 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
  line-height: 1.5;
  word-break: break-word;
}
.card__meta {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin-top: 6px;
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.card__meta code {
  font-family: var(--font-mono);
  color: var(--ink-700);
}
.card__detail {
  margin: var(--space-3) 0 0;
  padding: var(--space-2) var(--space-3);
  background: var(--ink-50);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-700);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 200px;
  overflow: auto;
}
.card__rule {
  margin-top: var(--space-2);
  font-size: var(--text-xs);
  color: var(--warning-dark);
}
.card__rule code {
  font-family: var(--font-mono);
}
.card__note {
  margin-top: var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-600);
}

.card__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-top: var(--space-3);
  padding-top: var(--space-3);
  border-top: 1px solid var(--border);
}
.card__expire {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.dot {
  width: 6px;
  height: 6px;
  border-radius: var(--radius-full);
  background: var(--ink-300);
}
.dot.is-urgent {
  background: var(--warning);
  /* 快过期的用呼吸点提示，但不闪得让人烦 */
  animation: pulse 1.6s ease-in-out infinite;
}
@keyframes pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}
.card__actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-left: auto;
}

/* ------------------------------------------------------------------ 时间线 */
.tl-title {
  font-weight: 600;
  font-size: var(--text-sm);
  color: var(--ink-900);
}
.tl-op {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.tl-note {
  font-size: var(--text-xs);
  color: var(--ink-600);
  margin-top: 4px;
}
.tl-move {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--ink-400);
  margin-top: 2px;
}
</style>
