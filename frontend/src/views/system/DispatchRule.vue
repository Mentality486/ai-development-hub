<template>
  <div v-loading="loading">
    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px">
      这五项决定任务派给谁。<b>合计必须始终是 100</b>，所以要一次性调完再保存 ——
      如果单独改一项，中间会经过合计 110 或 90 的状态，系统会拒绝。
      改完立刻生效，下一个任务就按新权重大分。
    </el-alert>

    <el-row :gutter="16">
      <el-col :span="14">
        <el-card shadow="never" header="五维权重">
          <div v-for="w in weightRows" :key="w.key" class="wrow">
            <div class="whead">
              <span class="wlabel">{{ w.label }}</span>
              <span class="wpct" :class="{ bad: !balanced }">{{ draft[w.key] }}</span>
            </div>
            <el-slider
              v-model="draft[w.key]"
              :min="0"
              :max="100"
              :step="1"
              show-input
              :show-input-controls="false"
              size="small"
              @input="clamp(w)"
            />
            <div class="whint">{{ w.hint }}</div>
          </div>

          <div class="wtotal" :class="totalClass">
            <span>合计</span>
            <b>{{ total }}</b>
            <span v-if="balanced" class="ok-text">· 可以保存</span>
            <span v-else class="bad-text">
              · 还差 {{ 100 - total > 0 ? `+${100 - total}` : total - 100 }}，不能保存
            </span>
          </div>

          <div class="wfoot">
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
          </div>
        </el-card>

        <el-card shadow="never" header="执行限制" style="margin-top: 16px">
          <div v-for="d in dispatchRows" :key="d.key" class="drow">
            <div class="dlabel">
              <span>{{ d.label }}</span>
              <div class="dhint">{{ d.hint }}</div>
            </div>
            <div class="dinput">
              <el-input-number
                :model-value="Number(draft[d.key])"
                :min="d.min"
                :max="d.max"
                size="small"
                controls-position="right"
                style="width: 130px"
                @update:model-value="(v: number | undefined) => (draft[d.key] = String(v ?? d.min))"
              />
              <el-button
                size="small"
                :disabled="String(draft[d.key]) === String(d.original)"
                :loading="savingKey === d.key"
                @click="onSaveOne(d)"
              >
                保存
              </el-button>
            </div>
          </div>
        </el-card>
      </el-col>

      <el-col :span="10">
        <el-card shadow="never" header="改动会影响什么">
          <div class="note">
            <p><b>能力匹配</b>调高：更倾向把活派给"这个任务类型它最擅长"的 Agent。
              调太高时，一个能力分高但经常失败的 Agent 也会被反复选中。</p>
            <p><b>历史成功率</b>调高：跑得多且成功的更受青睐。新 Agent 没有历史，
              按 60% 计算 —— 既不会被判死，也不会无理由压过老手。</p>
            <p><b>当前负载</b>调高：更倾向把活摊开，避免一个 Agent 堵住全部任务。
              调太低时，同一个 Agent 会被连续派多个任务然后排队。</p>
            <p><b>用户偏好</b>：只在用户点名某个 Agent 时给分，
              所以它的大小决定"点名的分量有多重"。</p>
            <p><b>执行成本</b>：目前三个 Agent 成本相同，这项暂不区分。
              接上不同计费的模型后才有实际效果。</p>
          </div>
        </el-card>

        <el-card shadow="never" header="当前生效的取值" style="margin-top: 16px">
          <el-descriptions :column="1" size="small" border>
            <el-descriptions-item label="能力匹配">{{ saved.weights.capability }}%</el-descriptions-item>
            <el-descriptions-item label="历史成功率">{{ saved.weights.success }}%</el-descriptions-item>
            <el-descriptions-item label="当前负载">{{ saved.weights.load }}%</el-descriptions-item>
            <el-descriptions-item label="用户偏好">{{ saved.weights.preference }}%</el-descriptions-item>
            <el-descriptions-item label="执行成本">{{ saved.weights.cost }}%</el-descriptions-item>
            <el-descriptions-item label="最后修改">
              {{ lastUpdated || '—' }}
            </el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-col>
    </el-row>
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
  type SettingItem,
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
  },
  {
    key: 'dispatch.timeout.minutes',
    label: '单次执行超时（分钟）',
    hint: '超过这个时间还没结束的执行会被判超时并终止，避免僵尸进程占着并发位',
    min: 1,
    max: 480,
  },
  {
    key: 'dispatch.queue.max',
    label: '队列上限',
    hint: '排队中的任务超过这个数就不再接收新任务',
    min: 1,
    max: 1000,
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

const draft = reactive<Record<string, string>>({})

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
const totalClass = computed(() => (balanced.value ? 'ok' : 'bad'))

/** 只有改动过才让保存按钮可点，避免用户以为"点了没反应"其实是没改。 */
const dirty = computed(() =>
  weightRows.value.some((r) => String(draft[r.key]) !== String(itemValue(r.key))),
)

const lastUpdated = computed(() => {
  const times = saved.value.items
    .map((i) => i.updatedAt)
    .filter(Boolean)
    .sort()
  return times.length ? times[times.length - 1] : ''
})

function itemValue(key: string): string {
  return saved.value.items.find((i) => i.settingKey === key)?.settingVal ?? ''
}

/**
 * 滑块允许滑到超出的位置，但即时把"合计"标红并禁用保存。
 * 不在这里强行改别人的值（比如自动从负载里扣）：用户看到数字被莫名改动会更困惑。
 */
function clamp(row: { key: string }) {
  const v = Number(draft[row.key])
  if (Number.isNaN(v)) draft[row.key] = '0'
  else if (v < 0) draft[row.key] = '0'
  else if (v > 100) draft[row.key] = '100'
}

function resetDraft() {
  for (const r of weightRows.value) draft[r.key] = itemValue(r.key)
  for (const d of DISPATCH_META) draft[d.key] = itemValue(d.key)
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
.wrow {
  margin-bottom: 18px;
}
.whead {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  margin-bottom: 2px;
}
.wlabel {
  font-weight: 600;
}
.wpct {
  font-variant-numeric: tabular-nums;
  font-weight: 600;
  color: var(--el-color-primary);
}
.wpct.bad {
  color: var(--el-color-danger);
}
.whint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.5;
  margin-top: -2px;
}
.wtotal {
  display: flex;
  align-items: baseline;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 6px;
  font-size: 13px;
}
.wtotal.ok {
  background: var(--el-color-success-light-9);
}
.wtotal.bad {
  background: var(--el-color-danger-light-9);
}
.wtotal b {
  font-size: 18px;
  font-variant-numeric: tabular-nums;
}
.wtotal.ok b {
  color: var(--el-color-success);
}
.wtotal.bad b {
  color: var(--el-color-danger);
}
.ok-text {
  color: var(--el-color-success);
}
.bad-text {
  color: var(--el-color-danger);
}
.wfoot {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 14px;
}
.dim {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.drow {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 10px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter);
}
.drow:last-child {
  border-bottom: none;
}
.dlabel span {
  font-weight: 600;
  font-size: 13px;
}
.dhint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.5;
  margin-top: 2px;
  max-width: 340px;
}
.dinput {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.note p {
  margin: 0 0 10px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
}
.note p:last-child {
  margin-bottom: 0;
}
</style>
