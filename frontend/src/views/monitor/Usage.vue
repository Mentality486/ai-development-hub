<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getUsage, getUsageRecent,
  type UsageOverview, type UsageRow
} from '@/api/identity'
import { fmtTimeSec } from '@/utils/time'
import { useAuthStore } from '@/stores/auth'

/**
 * 大模型用量看板。
 *
 * 这里刻意不显示"预估费用"：单价是供应商随时能改的东西，
 * 本地写死一张价目表，改了资费之后页面上的数字就是错的，而且看不出是错的。
 * 只报客观发生的 token 量与调用次数 —— 想知道花了多少钱，去供应商后台对一下。
 */

const auth = useAuthStore()

const overview = ref<UsageOverview | null>(null)
const recent = ref<Array<Record<string, unknown>>>([])
const loading = ref(false)
const days = ref(7)

const totals = computed(() => overview.value?.totals)
const byModel = computed(() => overview.value?.byModel ?? [])
const byScene = computed(() => overview.value?.byScene ?? [])
const byUser = computed(() => overview.value?.byUser ?? [])
const byDay = computed(() => overview.value?.byDay ?? [])

const RANGES = [
  { v: 7, t: '近 7 天' },
  { v: 14, t: '近 14 天' },
  { v: 30, t: '近 30 天' },
  { v: 0, t: '全部' }
]

/** 场景名翻译成人话。 */
const SCENE_TEXT: Record<string, string> = {
  stream: 'Web 对话',
  oneshot: '微信/接口对话',
  vision: '看图片',
  self_test: '连通性自检'
}
function sceneText(s?: string) {
  return s ? (SCENE_TEXT[s] ?? s) : '—'
}

/** 一条柱子占该组最大值的百分比。全为 0 时返回 0，避免除零。 */
function barPct(rows: UsageRow[], idx: number) {
  const max = Math.max(...rows.map((r) => Number(r.totalTokens) || 0), 1)
  return Math.round(((Number(rows[idx]?.totalTokens) || 0) * 100) / max)
}

function fmt(n?: number | null) {
  if (n == null) return '—'
  if (n < 1000) return String(n)
  if (n < 1000000) return (n / 1000).toFixed(1) + 'K'
  return (n / 1000000).toFixed(2) + 'M'
}

/**
 * 毫秒单独格式化，不能复用 fmt。
 *
 * 复用过的后果是"均 1833ms"被印成"均 1.8Kms" —— 因为 fmt 是给 token 计数的，
 * 它不认单位。屏幕上一旦出现"1.8Kms"，人第一反应是程序坏了，
 * 之后这一整页的数字都不敢信了。
 */
function fmtMs(n?: number | null) {
  if (n == null || n <= 0) return '—'
  if (n < 1000) return `${Math.round(n)}ms`
  if (n < 60000) return `${(n / 1000).toFixed(1)}s`
  return `${Math.floor(n / 60000)}m${Math.round((n % 60000) / 1000)}s`
}

/** 柱子的高度百分比。没量的日子返回 0 —— 画成一条 2% 的矮线会被当成"有量但很少"。 */
function dayPct(d: { totalTokens: number }) {
  const v = Number(d.totalTokens) || 0
  if (v <= 0) return 0
  const max = Math.max(...byDay.value.map((x) => Number(x.totalTokens) || 0), 1)
  // 有量但极小的日子保底 2%，否则一根 0.3% 的柱子看不见
  return Math.max(Math.round((v * 100) / max), 2)
}

function shortDay(day: string) {
  return day?.slice(5) ?? ''
}

/** 缓存的收益只在命中率够高时才值得说一句。 */
const cacheHint = computed(() => {
  const t = totals.value
  if (!t || !t.cachedTokens) return '没有命中过缓存'
  return `省下 ${fmt(t.cachedTokens)} tokens 的重复计费`
})

/** 失败数是 0 的时候不要写「失败也记账」，那是在吓一个没出事的系统。 */
const failHint = computed(() =>
  (totals.value?.failures ?? 0) > 0 ? '失败也记账：钱可能已经花了' : '没有失败调用'
)

async function load() {
  loading.value = true
  try {
    overview.value = await getUsage(days.value)
    recent.value = await getUsageRecent(20)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="page">
    <!-- 指标卡 -->
    <div class="stats">
      <div class="stat">
        <div class="stat__label">总 Token</div>
        <div class="stat__value">{{ fmt(totals?.totalTokens) }}</div>
        <div class="stat__sub">输入 {{ fmt(totals?.promptTokens) }} · 输出 {{ fmt(totals?.completionTokens) }}</div>
      </div>
      <div class="stat">
        <div class="stat__label">调用次数</div>
        <div class="stat__value">{{ fmt(totals?.calls) }}</div>
        <div class="stat__sub">会话 {{ fmt(totals?.sessions) }} 个</div>
      </div>
      <div class="stat">
        <div class="stat__label">缓存命中</div>
        <div class="stat__value">{{ totals?.cacheHitText ?? '—' }}</div>
        <div class="stat__sub">{{ cacheHint }}</div>
      </div>
      <div class="stat">
        <div class="stat__label">失败</div>
        <div class="stat__value" :class="{ 'is-bad': (totals?.failures ?? 0) > 0 }">
          {{ fmt(totals?.failures) }}
        </div>
        <div class="stat__sub">{{ failHint }}</div>
      </div>
    </div>

    <!-- 每日用量 -->
    <section class="panel">
      <div class="panel__head">
        <span>每日用量</span>
        <div class="chips">
          <button
            v-for="r in RANGES"
            :key="r.v"
            class="chip"
            :class="{ 'is-on': days === r.v }"
            @click="days = r.v; load()"
          >
            {{ r.t }}
          </button>
        </div>
      </div>

      <div v-if="byDay.length" class="days">
        <div v-for="d in byDay" :key="d.day" class="day-col">
          <div class="day-bar-wrap">
            <span v-if="dayPct(d) > 0" class="day-val">{{ fmt(d.totalTokens) }}</span>
            <el-tooltip :content="`${d.day}：${d.calls} 次调用`" placement="top">
              <div
                class="day-bar"
                :class="{ 'is-empty': dayPct(d) === 0 }"
                :style="{ height: dayPct(d) === 0 ? '3px' : dayPct(d) + '%' }"
              />
            </el-tooltip>
          </div>
          <div class="day-label">{{ shortDay(d.day) }}</div>
        </div>
      </div>
      <!-- 空态自绘：el-empty 的默认插画在这里是唯一的图形元素，会把"没数据"放大成"系统坏了" -->
      <div v-else class="blank">
        <div class="blank__t">这段时间没有调用记录</div>
        <div class="blank__d">去「跟{{ auth.aiLabel }}说话」发一条消息，或者让一个任务跑起来，这里就有数了。</div>
      </div>
    </section>

    <!-- 按模型 / 按场景 -->
    <div class="cols">
      <section class="panel">
        <div class="panel__head"><span>按模型</span></div>
        <template v-if="byModel.length">
          <div v-for="(m, i) in byModel" :key="m.model" class="row">
            <div class="row__top">
              <span class="row__name">{{ m.model }}</span>
              <span class="row__num">{{ fmt(m.totalTokens) }}</span>
            </div>
            <div class="bar"><div class="bar__fill" :style="{ width: barPct(byModel, i) + '%' }" /></div>
            <div class="row__sub">
              {{ m.calls }} 次 · 均 {{ fmtMs(m.avgDurationMs) }}
              <span v-if="(m.failures ?? 0) > 0" class="bad"> · 失败 {{ m.failures }}</span>
            </div>
          </div>
        </template>
        <div v-else class="blank blank--inline">
          <div class="blank__t">还没有数据</div>
        </div>
      </section>

      <section class="panel">
        <div class="panel__head"><span>按场景</span></div>
        <template v-if="byScene.length">
          <div v-for="(s, i) in byScene" :key="s.scene" class="row">
            <div class="row__top">
              <span class="row__name">{{ sceneText(s.scene) }}</span>
              <span class="row__num">{{ fmt(s.totalTokens) }}</span>
            </div>
            <div class="bar"><div class="bar__fill" :style="{ width: barPct(byScene, i) + '%' }" /></div>
            <div class="row__sub">
              {{ s.calls }} 次 · 输入 {{ fmt(s.promptTokens) }} / 输出 {{ fmt(s.completionTokens) }}
            </div>
          </div>
        </template>
        <div v-else class="blank blank--inline">
          <div class="blank__t">还没有数据</div>
        </div>
      </section>
    </div>

    <!-- 按人 -->
    <section class="panel">
      <div class="panel__head">
        <span>按人</span>
        <span class="panel__meta">系统级 = 没登录态时替整个中枢发起的那部分</span>
      </div>
      <el-table :data="byUser" size="small" :show-header="byUser.length > 0">
        <el-table-column label="账号" min-width="160">
          <template #default="{ row }">
            <span class="who">{{ row.userName ?? '系统' }}</span>
            <span v-if="row.userId == null" class="pill pill--mute">系统级</span>
          </template>
        </el-table-column>
        <el-table-column prop="calls" label="调用" width="90" align="right" />
        <el-table-column label="Token" width="120" align="right">
          <template #default="{ row }"><span class="num">{{ fmt(row.totalTokens) }}</span></template>
        </el-table-column>
        <template #empty>
          <div class="blank blank--inline">
            <div class="blank__t">还没有按账号的统计</div>
          </div>
        </template>
      </el-table>
    </section>

    <!-- 最近调用 -->
    <section class="panel">
      <div class="panel__head">
        <span>最近调用</span>
        <span class="panel__meta">排查「这笔 token 花在哪了」用</span>
      </div>
      <el-table :data="recent" size="small" :show-header="recent.length > 0">
        <el-table-column label="时间" width="164">
          <template #default="{ row }"><span class="num">{{ fmtTimeSec(row.createdAt as string) }}</span></template>
        </el-table-column>
        <el-table-column prop="model" label="模型" min-width="150" show-overflow-tooltip />
        <el-table-column label="场景" width="120">
          <template #default="{ row }">{{ sceneText(row.scene as string) }}</template>
        </el-table-column>
        <el-table-column label="输入" width="90" align="right">
          <template #default="{ row }"><span class="num">{{ fmt(row.promptTokens as number) }}</span></template>
        </el-table-column>
        <el-table-column label="输出" width="90" align="right">
          <template #default="{ row }"><span class="num">{{ fmt(row.completionTokens as number) }}</span></template>
        </el-table-column>
        <el-table-column label="耗时" width="90" align="right">
          <template #default="{ row }"><span class="num">{{ fmtMs(row.durationMs as number) }}</span></template>
        </el-table-column>
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <span class="res" :class="row.ok ? 'res--ok' : 'res--bad'">{{ row.ok ? '成功' : '失败' }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <div class="blank blank--inline">
            <div class="blank__t">还没有调用记录</div>
          </div>
        </template>
      </el-table>
    </section>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: 16px;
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
.stat__value.is-bad {
  color: var(--danger);
}
.stat__sub {
  font-size: var(--text-xs);
  color: var(--ink-500);
}

/* ---- 面板 ---- */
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
  margin-bottom: 12px;
}
.panel__meta {
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-400);
}
.panel .el-table {
  margin: 0 -18px -18px;
  width: calc(100% + 36px);
}

/* ---- 时间范围 chip ---- */
.chips {
  display: flex;
  gap: 6px;
}
.chip {
  border: 1px solid var(--border);
  background: var(--bg-surface);
  color: var(--ink-600);
  font-size: var(--text-xs);
  padding: 4px 10px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: all 0.15s ease;
}
.chip:hover {
  border-color: var(--brand-200);
  color: var(--brand-600);
}
.chip.is-on {
  background: var(--brand-50);
  border-color: var(--brand-200);
  color: var(--brand-700);
  font-weight: 600;
}

/* ---- 每日柱 ---- */
.days {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  height: 180px;
  padding-top: 8px;
}
.day-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  height: 100%;
  min-width: 0;
}
.day-bar-wrap {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  align-items: center;
}
.day-val {
  color: var(--ink-600);
  font-size: 11px;
  margin-bottom: 4px;
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
}
/* 柱子限宽：7 列铺满整宽会变成一块大方块，看不出这是"按天" */
.day-bar {
  width: 100%;
  max-width: 42px;
  background: linear-gradient(180deg, var(--brand-200), var(--brand-500));
  border-radius: 3px 3px 0 0;
  transition: height 0.3s ease;
}
/* 没量的日子留一条 3px 的灰线 —— 完全消失会让人以为那几天没渲染出来 */
.day-bar.is-empty {
  background: var(--ink-100);
}
.day-label {
  text-align: center;
  color: var(--ink-400);
  font-size: 11px;
  margin-top: 8px;
  font-variant-numeric: tabular-nums;
}

/* ---- 两列 ---- */
.cols {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 16px;
}

/* ---- 排行行 ---- */
.row {
  margin-bottom: 14px;
}
.row:last-child {
  margin-bottom: 0;
}
.row__top {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  margin-bottom: 5px;
  gap: 12px;
}
.row__name {
  font-size: var(--text-sm);
  color: var(--ink-700);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.row__num {
  font-size: var(--text-sm);
  color: var(--ink-900);
  font-weight: 600;
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  flex: 0 0 auto;
}
.bar {
  height: 5px;
  background: var(--ink-100);
  border-radius: var(--radius-full);
  overflow: hidden;
}
.bar__fill {
  height: 100%;
  background: var(--brand-500);
  border-radius: var(--radius-full);
  transition: width 0.3s ease;
}
.row__sub {
  color: var(--ink-400);
  font-size: 11px;
  margin-top: 5px;
}
.row__sub .bad {
  color: var(--danger);
}

/* ---- 表格内 ---- */
.num {
  font-variant-numeric: tabular-nums;
  color: var(--ink-700);
}
.who {
  margin-right: 6px;
}
.res {
  font-size: var(--text-xs);
}
.res--ok {
  color: var(--success-dark);
}
.res--bad {
  color: var(--danger);
}
.pill {
  display: inline-block;
  font-size: 10px;
  padding: 1px 6px;
  border-radius: var(--radius-sm);
  line-height: 1.6;
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}

/* ---- 空态 ---- */
.blank {
  padding: 36px 0 28px;
  text-align: center;
}
.blank--inline {
  padding: 24px 0;
}
.blank__t {
  font-size: var(--text-sm);
  color: var(--ink-600);
  font-weight: 500;
}
.blank__d {
  font-size: var(--text-xs);
  color: var(--ink-400);
  margin-top: 6px;
  line-height: 1.7;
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
