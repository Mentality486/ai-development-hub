<template>
  <div class="page" v-loading="loading">
    <div class="tip">
      <b>五项权重合计必须始终是 100。</b>
      所以要一次性调完再保存 —— 单独改一项会经过合计 110 或 90 的中间状态，后端会拒绝。
      保存后立刻生效，下一个任务就按新权重打分。
    </div>

    <div class="layout">
      <div class="layout__main">
        <!-- 权重 -->
        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">五维权重</h2>
            <span class="panel__hint">拖动滑块，或直接改数字</span>
          </header>

          <div v-for="w in weightRows" :key="w.key" class="wrow">
            <div class="wrow__head">
              <span class="wrow__label">{{ w.label }}</span>
              <!--
                数字单独成一列、用 tabular-nums。原来是 show-input 小输入框贴在
                滑块右边，1600px 下只有 140px 宽且默认显示 0 —— 滑块与数字互相
                打架，读数还得眯眼。
              -->
              <span class="wrow__val" :class="{ 'is-bad': !balanced }">{{ draft[w.key] }}</span>
            </div>
            <el-slider
              v-model="draft[w.key]"
              :min="0"
              :max="100"
              :step="1"
              :show-tooltip="false"
              size="small"
            />
            <div class="wrow__hint">{{ w.hint }}</div>
          </div>

          <!-- 合计：够 100 才绿，不够就红并说清差多少 -->
          <div class="total" :class="balanced ? 'total--ok' : 'total--bad'">
            <span class="total__label">合计</span>
            <span class="total__bar">
              <span class="total__fill" :style="{ width: Math.min(total, 100) + '%' }" />
            </span>
            <b class="total__num">{{ total }}</b>
            <span class="total__state">{{ balanced ? '可以保存' : `还差 ${100 - total > 0 ? '+' + (100 - total) : total - 100}` }}</span>
          </div>

          <footer class="panel__foot">
            <el-button size="small" @click="resetDraft">重置</el-button>
            <el-button
              type="primary"
              size="small"
              :disabled="!balanced || !dirty"
              :loading="saving"
              @click="onSaveWeights"
            >
              保存权重
            </el-button>
            <span v-if="!dirty" class="dim">没有改动</span>
            <span v-else-if="!balanced" class="dim dim--bad">合计不是 100，不能保存</span>
            <span v-else class="dim">保存后下一个任务生效</span>
          </footer>
        </section>

        <!-- 执行限制 -->
        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">执行限制</h2>
            <span class="panel__hint">改完单独保存，互不影响</span>
          </header>
          <div v-for="d in dispatchRows" :key="d.key" class="drow">
            <div class="drow__text">
              <div class="drow__label">{{ d.label }}</div>
              <div class="drow__hint">{{ d.hint }}</div>
            </div>
            <div class="drow__input">
              <el-input-number
                v-model="draft[d.key]"
                :min="d.min"
                :max="d.max"
                size="small"
                controls-position="right"
                style="width: 118px"
              />
              <el-button
                size="small"
                :disabled="String(draft[d.key]) === String(d.original)"
                :loading="savingKey === d.key"
                @click="onSaveOne(d)"
              >
                {{ String(draft[d.key]) === String(d.original) ? '已保存' : '保存' }}
              </el-button>
            </div>
          </div>
        </section>
      </div>

      <aside class="layout__side">
        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">当前生效</h2>
            <span class="panel__hint">{{ lastUpdated ? fmt(lastUpdated) : '—' }}</span>
          </header>
          <div class="eff">
            <div v-for="w in savedWeightRows" :key="w.label" class="eff__row">
              <span class="eff__label">{{ w.label }}</span>
              <span class="eff__bar"><span class="eff__fill" :style="{ width: w.pct + '%' }" /></span>
              <span class="eff__num">{{ w.pct }}%</span>
            </div>
          </div>
          <div class="eff__sep" />
          <div v-for="d in savedDispatchRows" :key="d.label" class="eff__row eff__row--plain">
            <span class="eff__label">{{ d.label }}</span>
            <span class="eff__val">{{ d.value }}</span>
          </div>
        </section>

        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">改动会影响什么</h2>
          </header>
          <div class="note">
            <p><b>能力匹配</b>调高：更倾向把活派给「这个任务类型它最擅长」的 Agent。调太高时，一个能力分高但经常失败的 Agent 也会被反复选中。</p>
            <p><b>历史成功率</b>调高：跑得多且成功的更受青睐。新 Agent 没有历史，按 60% 计算 —— 既不会被判死，也不会无理由压过老手。</p>
            <p><b>当前负载</b>调高：更倾向把活摊开，避免一个 Agent 堵住全部任务。调太低时，同一个 Agent 会被连续派多个任务然后排队。</p>
            <p><b>用户偏好</b>：只在用户点名某个 Agent 时给分，所以它的大小决定「点名的分量有多重」。</p>
            <p><b>执行成本</b>：目前三个 Agent 成本相同，这项暂不区分。接上不同计费的模型后才有实际效果。</p>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  listSettings,
  updateSetting,
  updateWeights,
  type SettingBundle,
} from '@/api/setting'

/** 与后端 SettingService 的键名一一对应。 */
const KEYS = {
  capability: 'dispatch.weight.capability',
  success: 'dispatch.weight.success',
  load: 'dispatch.weight.load',
  preference: 'dispatch.weight.preference',
  cost: 'dispatch.weight.cost',
} as const

type WeightKey = keyof typeof KEYS

const WEIGHT_META: Record<WeightKey, { label: string; hint: string }> = {
  capability: {
    label: '能力匹配',
    hint: '任务类型对应的能力权重在候选之间差异最大，占比高才能把活派给真正会干的人',
  },
  success: { label: '历史成功率', hint: '跑得多且成功的更受青睐；新 Agent 无历史时按 60% 计' },
  load: { label: '当前负载', hint: '按「已用并发 / 最大并发」扣分，把活摊开' },
  preference: { label: '用户偏好', hint: '用户在任务里点名某个 Agent 时给它加的分' },
  cost: { label: '执行成本', hint: '各 Agent 单次执行相对成本的倒数，目前三者相同' },
}

const DISPATCH_META = [
  {
    key: 'dispatch.retry.max',
    label: '失败自动重试次数',
    hint: '失败后自动换一个 Agent 重试的次数。设太大会让坏任务反复烧时间',
    min: 0,
    max: 10,
    unit: '次',
  },
  {
    key: 'dispatch.timeout.minutes',
    label: '单次执行超时',
    hint: '超过这个时间还没结束的执行会被判超时并终止，避免僵尸进程占着并发位',
    min: 1,
    max: 480,
    unit: '分钟',
  },
  {
    key: 'dispatch.queue.max',
    label: '队列上限',
    hint: '排队中的任务超过这个数就不再接收新任务',
    min: 1,
    max: 1000,
    unit: '个',
  },
]

const loading = ref(false)
const saving = ref(false)
const savingKey = ref('')
const saved = ref<SettingBundle>({
  items: [],
  weights: { capability: 40, success: 25, load: 15, preference: 12, cost: 8, total: 100, balanced: true },
  dispatch: { retryMax: 2, timeoutMinutes: 30, queueMax: 50 },
  // 本页不显示 effective（那是「系统配置」页的事），但类型里它是必填的 ——
  // 后端每次都会返回，这里给一组与后端默认值一致的值，避免初值渲染时出现 undefined。
  effective: {
    auditRetentionDays: 180,
    approvalExpireMinutes: 30,
    agentRunTimeoutMinutes: 30,
    memoryPerScope: 8,
    memoryItemChars: 500,
    memoryTotalChars: 3000,
  },
})

/**
 * 草稿必须是 number，不能是 string。
 *
 * <p>原先用 `Record<string, string>` 加 `show-input`：el-slider 拿到的
 * modelValue 是 `"40"` 这种字符串，它不认，滑块位置与输入框都渲染成 0 ——
 * 而右边的百分比标签读的是同一份 `"40"`，显示正确。
 * 结果就是"标签写 40、滑块和数字都是 0"，看起来像权重被清空了。
 * 这种不一致比单纯样式问题更糟：它让人不敢点保存。
 */
const draft = reactive<Record<string, number>>({})

const weightRows = computed(() =>
  (Object.keys(KEYS) as WeightKey[]).map((k) => ({
    key: KEYS[k],
    label: WEIGHT_META[k].label,
    hint: WEIGHT_META[k].hint,
  })),
)

const dispatchRows = computed(() =>
  DISPATCH_META.map((d) => {
    const item = saved.value.items.find((i) => i.settingKey === d.key)
    return { ...d, original: item?.settingVal ?? '', item }
  }),
)

const total = computed(() =>
  weightRows.value.reduce((sum, r) => sum + (Number(draft[r.key]) || 0), 0),
)
const balanced = computed(() => total.value === 100)

/** 只有改动过才让保存按钮可点，避免用户以为"点了没反应"其实是没改。 */
const dirty = computed(() =>
  weightRows.value.some((r) => String(draft[r.key]) !== String(itemValue(r.key))),
)

const lastUpdated = computed(() => {
  const times = saved.value.items
    .map((i) => i.updatedAt)
    .filter(Boolean)
    .sort()
  return times.length ? (times[times.length - 1] as string) : ''
})

/** 右栏「当前生效」直接读库里的值，不读草稿 —— 它回答的是"现在跑的是哪套"。 */
const savedWeightRows = computed(() =>
  (Object.keys(KEYS) as WeightKey[]).map((k) => ({
    label: WEIGHT_META[k].label,
    pct: (saved.value.weights as unknown as Record<string, number>)[k] ?? 0,
  })),
)
const savedDispatchRows = computed(() =>
  dispatchRows.value.map((d) => {
    const meta = DISPATCH_META.find((m) => m.key === d.key)
    return { label: d.label, value: `${d.original || '—'} ${meta?.unit ?? ''}` }
  }),
)

function fmt(v?: string) {
  if (!v) return '—'
  return v.replace('T', ' ').slice(0, 16)
}

function itemValue(key: string): string {
  return saved.value.items.find((i) => i.settingKey === key)?.settingVal ?? ''
}

function toNum(v: string, fallback = 0): number {
  const n = Number(v)
  return Number.isFinite(n) ? n : fallback
}

function resetDraft() {
  for (const r of weightRows.value) draft[r.key] = toNum(itemValue(r.key))
  for (const d of DISPATCH_META) draft[d.key] = toNum(itemValue(d.key), d.min)
}

async function reload() {
  loading.value = true
  try {
    saved.value = await listSettings('dispatch')
    resetDraft()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onSaveWeights() {
  if (!balanced.value) {
    ElMessage.warning(`合计是 ${total.value}，必须是 100`)
    return
  }
  saving.value = true
  try {
    const values: Record<string, string> = {}
    for (const r of weightRows.value) values[r.key] = String(draft[r.key])
    await updateWeights(values)
    ElMessage.success('已保存，下一个任务就按新权重派')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function onSaveOne(row: { key: string; label: string; original: string }) {
  savingKey.value = row.key
  try {
    await updateSetting(row.key, String(draft[row.key]), row.original)
    ElMessage.success(`「${row.label}」已保存`)
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingKey.value = ''
  }
}

onMounted(reload)
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.tip {
  padding: var(--space-2) var(--space-3);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-600);
}

.layout {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}
.layout__main,
.layout__side {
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
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.panel__title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__hint {
  font-size: 11px;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.panel__foot {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

/* ---------------------------------------------------------------- 权重行 */
.wrow {
  padding: var(--space-2) 0;
}
.wrow + .wrow {
  border-top: 1px dashed var(--border);
}
.wrow__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
}
.wrow__label {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-800);
}
.wrow__val {
  font-size: var(--text-lg);
  font-weight: 650;
  color: var(--brand-600);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
  line-height: 1;
}
.wrow__val.is-bad {
  color: var(--danger);
}
.wrow__hint {
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.5;
  margin-top: -2px;
}

/* 滑块压薄一点，五行排下来不至于像一堆横条 */
.wrow :deep(.el-slider) {
  height: 24px;
  margin: 2px 0 4px;
}
.wrow :deep(.el-slider__runway) {
  height: 6px;
}
.wrow :deep(.el-slider__bar) {
  height: 6px;
}
.wrow :deep(.el-slider__button) {
  width: 14px;
  height: 14px;
  border-width: 2px;
}

/* ---------------------------------------------------------------- 合计 */
.total {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
}
.total--ok {
  background: var(--success-bg);
  border: 1px solid #cdebd8;
}
.total--bad {
  background: var(--danger-bg);
  border: 1px solid #f7d2d2;
}
.total__label {
  color: var(--ink-600);
}
/* 用进度条表达"离 100 还有多远"，比只给个数字直观 */
.total__bar {
  flex: 1;
  height: 5px;
  border-radius: var(--radius-full);
  background: rgba(0, 0, 0, 0.07);
  overflow: hidden;
}
.total__fill {
  display: block;
  height: 100%;
  border-radius: var(--radius-full);
  transition: width 0.2s;
}
.total--ok .total__fill {
  background: var(--success);
}
.total--bad .total__fill {
  background: var(--danger);
}
.total__num {
  font-size: var(--text-md);
  font-variant-numeric: tabular-nums;
}
.total--ok .total__num {
  color: var(--success-dark);
}
.total--bad .total__num {
  color: var(--danger-dark);
}
.total__state {
  color: var(--ink-500);
}

.dim {
  font-size: 11px;
  color: var(--ink-400);
}
.dim--bad {
  color: var(--danger);
}

/* ---------------------------------------------------------------- 执行限制 */
.drow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-3) 0;
}
.drow + .drow {
  border-top: 1px dashed var(--border);
}
.drow__label {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-800);
}
.drow__hint {
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.5;
  margin-top: 2px;
  max-width: 420px;
}
.drow__input {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex: none;
}

/* ---------------------------------------------------------------- 右栏 */
.eff {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.eff__row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--text-xs);
}
.eff__row--plain {
  justify-content: space-between;
}
.eff__label {
  width: 72px;
  flex: none;
  color: var(--ink-500);
}
.eff__bar {
  flex: 1;
  height: 5px;
  border-radius: var(--radius-full);
  background: var(--ink-100);
  overflow: hidden;
}
.eff__fill {
  display: block;
  height: 100%;
  border-radius: var(--radius-full);
  background: var(--brand-400, var(--brand-500));
  opacity: 0.75;
}
.eff__num {
  width: 34px;
  flex: none;
  text-align: right;
  color: var(--ink-700);
  font-variant-numeric: tabular-nums;
}
.eff__val {
  color: var(--ink-800);
  font-variant-numeric: tabular-nums;
}
.eff__sep {
  height: 1px;
  background: var(--border);
  margin: var(--space-3) 0;
}

.note p {
  margin: 0 0 9px;
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-600);
}
.note p:last-child {
  margin-bottom: 0;
}
.note b {
  color: var(--ink-800);
}

@media (max-width: 1180px) {
  .layout {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
