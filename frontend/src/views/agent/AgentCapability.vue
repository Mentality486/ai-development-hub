<template>
  <div v-loading="loading">
    <el-alert
      type="info" :closable="false" show-icon style="margin-bottom: 16px"
      title="一张表改完所有 Agent 的能力权重。每格可直接编辑，改完立刻生效并留痕。权重只是初始画像，最终排序会叠加历史成功率。"
    />

    <el-card shadow="never">
      <template #header>
        <div class="head">
          <span>能力权重矩阵</span>
          <div class="head-right">
            <span class="hint">0 = 不具备此能力 · 60 = 能凑合 · 90+ = 专长</span>
            <el-button size="small" @click="load">刷新</el-button>
          </div>
        </div>
      </template>

      <el-table :data="rows" size="small" border>
        <el-table-column prop="capabilityName" label="能力" width="160" fixed>
          <template #default="{ row }">
            <div class="cap-name">{{ row.capabilityName }}</div>
            <div class="cap-code">{{ row.capabilityCode }}</div>
          </template>
        </el-table-column>

        <el-table-column
          v-for="col in columns" :key="col.key" :label="col.label" align="center"
        >
          <template #default="{ row }">
            <div class="cell">
              <el-input-number
                :model-value="row.agents[col.key] ?? 0"
                :min="0" :max="100" :step="5" size="small" controls-position="right"
                style="width: 96px"
                @change="(v: number | undefined) => onChange(row, col, v)"
              />
              <el-tag v-if="isTop(row, col.key)" size="small" type="success" effect="plain">最强</el-tag>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <div class="foot">
        <span class="hint">共 {{ rows.length }} 项能力 × {{ columns.length }} 个 Agent。改动实时写入数据库。</span>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getCapabilityMatrix, listAgents, updateWeight, getCapabilities, type CapabilityMatrixRow, type AgentView } from '@/api/agent'

const rows = ref<CapabilityMatrixRow[]>([])
const agents = ref<AgentView[]>([])
const loading = ref(false)
/** agentKey -> 该 Agent 的能力 code -> capabilityId，用于把矩阵单元格映射回可更新的记录。 */
const capIds = ref<Record<string, Record<string, number>>>({})

const columns = computed(() =>
  agents.value.map((a) => ({ key: a.agentKey, label: `${a.displayName}\n${a.statusLabel}` }))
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

/** 该行权重最高的 Agent，用于一眼看出"这个活谁最强"。 */
function isTop(row: CapabilityMatrixRow, key: string) {
  const vals = Object.entries(row.agents)
  const max = Math.max(...vals.map(([, v]) => v))
  return max > 0 && row.agents[key] === max && vals.filter(([, v]) => v === max).length === 1
}

onMounted(load)
</script>

<style scoped>
.head { display: flex; align-items: center; justify-content: space-between; }
.head-right { display: flex; align-items: center; gap: 12px; }
.hint { color: var(--ink-500); font-size: 12px; }
.cap-name { font-weight: 500; }
.cap-code { color: var(--ink-400); font-size: 11px; font-family: ui-monospace, Menlo, monospace; }
.cell { display: flex; align-items: center; justify-content: center; gap: 6px; }
.foot { margin-top: 12px; }
</style>
