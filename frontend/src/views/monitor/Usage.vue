<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getUsage, getUsageRecent,
  type UsageOverview, type UsageRow
} from '@/api/identity'

/**
 * 大模型用量看板。
 *
 * 这里刻意不显示"预估费用"：单价是供应商随时能改的东西，
 * 本地写死一张价目表，改了资费之后页面上的数字就是错的，而且看不出是错的。
 * 只报客观发生的 token 量与调用次数 —— 想知道花了多少钱，去供应商后台对一下。
 */

const overview = ref<UsageOverview | null>(null)
const recent = ref<Array<Record<string, unknown>>>([])
const loading = ref(false)
const days = ref(7)

const totals = computed(() => overview.value?.totals)
const byModel = computed(() => overview.value?.byModel ?? [])
const byScene = computed(() => overview.value?.byScene ?? [])
const byUser = computed(() => overview.value?.byUser ?? [])
const byDay = computed(() => overview.value?.byDay ?? [])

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
  <div v-loading="loading" class="usage-page">
    <!-- 第一行：关键数字 -->
    <div class="stat-row">
      <el-card shadow="never" class="stat">
        <div class="stat-label">总 Token</div>
        <div class="stat-value">{{ fmt(totals?.totalTokens) }}</div>
        <div class="stat-sub">
          输入 {{ fmt(totals?.promptTokens) }} · 输出 {{ fmt(totals?.completionTokens) }}
        </div>
      </el-card>
      <el-card shadow="never" class="stat">
        <div class="stat-label">调用次数</div>
        <div class="stat-value">{{ fmt(totals?.calls) }}</div>
        <div class="stat-sub">会话 {{ fmt(totals?.sessions) }} 个</div>
      </el-card>
      <el-card shadow="never" class="stat">
        <div class="stat-label">缓存命中</div>
        <div class="stat-value">{{ totals?.cacheHitText ?? '—' }}</div>
        <div class="stat-sub">命中 {{ fmt(totals?.cachedTokens) }} tokens</div>
      </el-card>
      <el-card shadow="never" class="stat">
        <div class="stat-label">失败</div>
        <div class="stat-value" :class="{ bad: (totals?.failures ?? 0) > 0 }">
          {{ fmt(totals?.failures) }}
        </div>
        <div class="stat-sub">失败也记账：钱可能已经花了</div>
      </el-card>
    </div>

    <!-- 第二行：趋势 + 模型 -->
    <el-card shadow="never" class="block">
      <template #header>
        <div class="block-hd">
          <b>每日用量</b>
          <el-radio-group v-model="days" size="small" @change="load">
            <el-radio-button :value="7">近 7 天</el-radio-button>
            <el-radio-button :value="14">近 14 天</el-radio-button>
            <el-radio-button :value="30">近 30 天</el-radio-button>
            <el-radio-button :value="0">全部</el-radio-button>
          </el-radio-group>
        </div>
      </template>
      <div class="days">
        <div v-for="d in byDay" :key="d.day" class="day-col">
          <div class="day-bar-wrap">
            <span v-if="dayPct(d) > 0" class="day-val">{{ fmt(d.totalTokens) }}</span>
            <el-tooltip
              :content="`${d.day}：${d.calls} 次调用`"
              placement="top"
            >
              <div
                class="day-bar"
                :class="{ empty: dayPct(d) === 0 }"
                :style="{ height: dayPct(d) === 0 ? '0px' : dayPct(d) + '%' }"
              ></div>
            </el-tooltip>
          </div>
          <div class="day-label">{{ shortDay(d.day) }}</div>
        </div>
        <el-empty v-if="!byDay.length" description="还没有调用记录" :image-size="60" />
      </div>    </el-card>

    <div class="two-col">
      <el-card shadow="never">
        <template #header><b>按模型</b></template>
        <div v-if="!byModel.length" class="empty-tip">还没有数据</div>
        <div v-for="(m, i) in byModel" :key="m.model" class="row">
          <div class="row-top">
            <span class="row-name">{{ m.model }}</span>
            <span class="row-num">{{ fmt(m.totalTokens) }}</span>
          </div>
          <el-progress :percentage="barPct(byModel, i)" :stroke-width="6" :show-text="false" />
          <div class="row-sub">
            {{ m.calls }} 次 · 均 {{ fmtMs(m.avgDurationMs) }}
            <span v-if="(m.failures ?? 0) > 0" class="bad"> · 失败 {{ m.failures }}</span>
          </div>
        </div>
      </el-card>

      <el-card shadow="never">
        <template #header><b>按场景</b></template>
        <div v-if="!byScene.length" class="empty-tip">还没有数据</div>
        <div v-for="(s, i) in byScene" :key="s.scene" class="row">
          <div class="row-top">
            <span class="row-name">{{ sceneText(s.scene) }}</span>
            <span class="row-num">{{ fmt(s.totalTokens) }}</span>
          </div>
          <el-progress :percentage="barPct(byScene, i)" :stroke-width="6" :show-text="false" />
          <div class="row-sub">
            {{ s.calls }} 次 · 输入 {{ fmt(s.promptTokens) }} / 输出 {{ fmt(s.completionTokens) }}
          </div>
        </div>
      </el-card>
    </div>

    <el-card shadow="never">
      <template #header><b>按人</b></template>
      <el-table :data="byUser" size="small">
        <el-table-column prop="userName" label="账号" min-width="140">
          <template #default="{ row }">
            {{ row.userName ?? '系统' }}
            <el-tag v-if="row.userId == null" size="small" type="info">系统级</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="calls" label="调用" width="90" />
        <el-table-column label="Token" width="120">
          <template #default="{ row }">{{ fmt(row.totalTokens) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="block-hd">
          <b>最近调用</b>
          <span class="tip">排查"这笔 token 花在哪了"用</span>
        </div>
      </template>
      <el-table :data="recent" size="small">
        <el-table-column prop="createdAt" label="时间" width="170" />
        <el-table-column prop="model" label="模型" min-width="150" />
        <el-table-column label="场景" width="110">
          <template #default="{ row }">{{ sceneText(row.scene as string) }}</template>
        </el-table-column>
        <el-table-column label="输入" width="90">
          <template #default="{ row }">{{ fmt(row.promptTokens as number) }}</template>
        </el-table-column>
        <el-table-column label="输出" width="90">
          <template #default="{ row }">{{ fmt(row.completionTokens as number) }}</template>
        </el-table-column>
        <el-table-column label="耗时" width="90">
          <template #default="{ row }">{{ fmtMs(row.durationMs as number) }}</template>
        </el-table-column>
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.ok" type="success" size="small">成功</el-tag>
            <el-tag v-else type="danger" size="small">失败</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.usage-page { display: flex; flex-direction: column; gap: 16px; }
.stat-row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; }
.stat-label { color: var(--ink-500); font-size: 12px; margin-bottom: 6px; }
.stat-value { font-size: 26px; font-weight: 600; color: var(--ink-900); line-height: 1.2; }
.stat-value.bad { color: var(--danger); }
.stat-sub { color: var(--ink-400); font-size: 12px; margin-top: 6px; line-height: 1.6; }

.block-hd { display: flex; align-items: center; justify-content: space-between; }
.tip { color: var(--ink-400); font-size: 12px; }

.days { display: flex; align-items: flex-end; gap: 8px; height: 180px; padding-top: 8px; }
.day-col { flex: 1; display: flex; flex-direction: column; justify-content: flex-end; height: 100%; min-width: 0; }
.day-bar-wrap { flex: 1; display: flex; flex-direction: column; justify-content: flex-end; align-items: center; }
.day-val { color: var(--ink-600); font-size: 11px; margin-bottom: 3px; font-family: var(--font-mono); }
/* 柱子限宽：7 列铺满整宽会变成一块大方块，看不出这是"按天" */
.day-bar {
  width: 100%;
  max-width: 42px;
  background: linear-gradient(180deg, #79bbff, var(--brand-500));
  border-radius: 3px 3px 0 0;
  min-height: 2px;
  transition: height 0.3s;
}
.day-bar.empty { min-height: 0; background: none; }
.day-label { text-align: center; color: var(--ink-400); font-size: 11px; margin-top: 6px; }

.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
.row { margin-bottom: 14px; }
.row-top { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 4px; }
.row-name { font-size: 13px; color: var(--ink-600); word-break: break-all; }
.row-num { font-size: 13px; color: var(--ink-900); font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.row-sub { color: var(--ink-400); font-size: 11px; margin-top: 4px; }
.row-sub .bad { color: var(--danger); }
.empty-tip { color: var(--ink-400); font-size: 13px; padding: 20px 0; text-align: center; }
</style>
