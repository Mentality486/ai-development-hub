<template>
  <div class="page" v-loading="loading">
    <div class="tip">
      <b>一张表改完所有 Agent 的能力权重。</b>
      每格可直接编辑，改完立刻生效并留痕。权重只是初始画像 ——
      最终排序会叠加历史成功率、当前负载与用户偏好，所以这里调的分数不是最终得分。
    </div>

    <section class="panel">
      <header class="panel__head">
        <div class="panel__title-wrap">
          <h2 class="panel__title">能力权重矩阵</h2>
          <span class="panel__count">{{ rows.length }} 项能力 × {{ columns.length }} 个 Agent</span>
        </div>
        <div class="panel__act">
          <span class="legend">
            <i class="legend__chip legend__chip--high" />专长 90+
            <i class="legend__chip legend__chip--mid" />能凑合 60
            <i class="legend__chip legend__chip--low" />不具备 0
          </span>
          <el-button size="small" @click="load">刷新</el-button>
        </div>
      </header>

      <div class="grid-wrap">
        <el-table :data="rows" size="small" border class="matrix">
          <el-table-column prop="capabilityName" label="能力" width="176" fixed>
            <template #default="{ row }">
              <div class="cap-name">{{ row.capabilityName }}</div>
              <div class="cap-code">{{ row.capabilityCode }}</div>
            </template>
          </el-table-column>

          <el-table-column v-for="col in columns" :key="col.key" align="center" min-width="150">
            <!--
              表头不能塞 \n：el-table 的 label 是纯文本，换行不会生效，
              原来这里想显示两行（名字 + 状态）结果全挤成一行。
              用 header slot 才能真正排版。
            -->
            <template #header>
              <div class="col-head">
                <span class="col-head__name">{{ col.label }}</span>
                <span class="col-head__st">
                  <i class="dot" :class="col.online ? 'dot--ok' : 'dot--off'" />
                  {{ col.status }}
                </span>
              </div>
            </template>
            <template #default="{ row }">
              <div class="cell-wrap">
                <div class="cell" :class="{ 'is-top': isTop(row, col.key) }">
                  <el-input-number
                    :model-value="row.agents[col.key] ?? 0"
                    :min="0"
                    :max="100"
                    :step="5"
                    size="small"
                    controls-position="right"
                    :class="'w-' + levelOf(row.agents[col.key] ?? 0)"
                    style="width: 92px"
                    @change="(v: number | undefined) => onChange(row, col, v)"
                  />
                  <span v-if="isTop(row, col.key)" class="best">最强</span>
                </div>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <footer class="panel__foot">
        改动实时写入数据库。数值 0 表示不具备，60 表示能凑合，90 以上算专长。
      </footer>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getCapabilityMatrix, listAgents, updateWeight, getCapabilities,
  type CapabilityMatrixRow,
} from '@/api/agent'

const rows = ref<CapabilityMatrixRow[]>([])
const agents = ref<{ id: number; agentKey: string; displayName: string; statusLabel?: string }[]>([])
const loading = ref(false)
/** agentKey -> 该 Agent 的能力 code -> capabilityId，用于把矩阵单元格映射回可更新的记录。 */
const capIds = ref<Record<string, Record<string, number>>>({})

const columns = computed(() =>
  agents.value.map((a) => ({
    key: a.agentKey,
    label: a.displayName,
    status: a.statusLabel ?? '',
    online: /在线|ONLINE|可用/i.test(a.statusLabel ?? ''),
  }))
)

async function load() {
  loading.value = true
  try {
    const [m, list] = await Promise.all([getCapabilityMatrix(), listAgents()])
    rows.value = m
    agents.value = list.items
    const map: Record<string, Record<string, number>> = {}
    await Promise.all(
      list.items.map(async (a) => {
        const caps = await getCapabilities(a.id)
        map[a.agentKey] = Object.fromEntries(caps.map((c) => [c.capabilityCode, c.id]))
      })
    )
    capIds.value = map
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onChange(row: CapabilityMatrixRow, col: { key: string }, v: number | undefined) {
  const weight = v ?? 0
  const agent = agents.value.find((a) => a.agentKey === col.key)
  const capId = capIds.value[col.key]?.[row.capabilityCode]
  if (!agent || !capId) {
    ElMessage.error('缺少能力记录，无法保存')
    return
  }
  try {
    await updateWeight(agent.id, capId, weight)
    row.agents[col.key] = weight
    ElMessage.success(`${agent.displayName} · ${row.capabilityName} = ${weight}`)
  } catch (e) {
    ElMessage.error((e as Error).message)
    await load()
  }
}

/** 该行权重最高的 Agent，用于一眼看出"这个活谁最强"。平手不算，因为平手时标谁都不对。 */
function isTop(row: CapabilityMatrixRow, key: string) {
  const vals = Object.entries(row.agents)
  const max = Math.max(...vals.map(([, v]) => v))
  return max > 0 && row.agents[key] === max && vals.filter(([, v]) => v === max).length === 1
}

/** 分三档给单元格上色：0 灰、60 上下中性、90+ 高亮。靠底色扫列比读数字快。 */
function levelOf(v: number): 'high' | 'mid' | 'low' {
  if (v >= 85) return 'high'
  if (v >= 40) return 'mid'
  return 'low'
}

onMounted(load)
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

.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
}
.panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
  flex-wrap: wrap;
}
.panel__title-wrap {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
}
.panel__title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__count {
  font-size: var(--text-xs);
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.panel__act {
  display: flex;
  align-items: center;
  gap: var(--space-3);
}

/* 图例：三个色块对应三档，比一句"0 = 不具备 · 60 = 能凑合"直观 */
.legend {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  color: var(--ink-400);
}
.legend__chip {
  width: 9px;
  height: 9px;
  border-radius: 3px;
  display: inline-block;
}
.legend__chip + .legend__chip {
  margin-left: 7px;
}
.legend__chip--high {
  background: var(--success-bg);
  border: 1px solid var(--border-ok);
}
.legend__chip--mid {
  background: var(--bg-subtle);
  border: 1px solid var(--border-strong);
}
.legend__chip--low {
  background: var(--ink-100);
  border: 1px solid var(--border);
}

.grid-wrap {
  overflow-x: auto;
}
.matrix {
  min-width: 100%;
}

.cap-name {
  font-size: var(--text-sm);
  font-weight: 550;
  color: var(--ink-800);
  line-height: 1.4;
}
.cap-code {
  color: var(--ink-400);
  font-size: 10px;
  font-family: var(--font-mono);
  margin-top: 1px;
}

/* 表头两行：名字 + 在线状态 */
.col-head {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  line-height: 1.4;
}
.col-head__name {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-800);
}
.col-head__st {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 10px;
  font-weight: 400;
  color: var(--ink-400);
}
.dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  flex: none;
}
.dot--ok {
  background: var(--success);
}
.dot--off {
  background: var(--ink-300);
}

/*
  绿底只包住输入框，不铺满整格。
  el-table 的单元格内容默认是块级、撑满可用宽度，直接给 .cell 上底色会变成
  一整条横贯的绿带 —— 一屏十行绿十次，反而看不出是哪格最强。
*/
.cell-wrap {
  display: flex;
  justify-content: center;
}
.cell {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  padding: 3px 7px;
  border-radius: var(--radius-sm);
}
/* 最强的那格淡绿底，横着扫一行就能看出"这活谁最行" */
.cell.is-top {
  background: var(--success-bg);
}
.best {
  font-size: 9px;
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--bg-surface);
  border: 1px solid var(--border-ok);
  color: var(--success-dark);
  letter-spacing: 0.02em;
  flex: none;
}

/* 三档底色：改的是 el-input-number 的外层 wrapper */
.w-high :deep(.el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--border-ok) inset;
  background: var(--success-bg);
}
.w-mid :deep(.el-input__wrapper) {
  background: var(--bg-surface);
}
.w-low :deep(.el-input__wrapper) {
  background: var(--bg-subtle);
  box-shadow: 0 0 0 1px var(--border) inset;
}
.w-low :deep(.el-input__inner) {
  color: var(--ink-400);
}

.panel__foot {
  margin-top: var(--space-3);
  font-size: 11px;
  color: var(--ink-400);
}
</style>
