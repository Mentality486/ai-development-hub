<template>
  <div v-loading="loading">
    <div class="head">
      <el-button text @click="$router.push('/agents')">← 返回列表</el-button>
      <el-button type="primary" size="small" :loading="checking" @click="onCheck">重新检查</el-button>
    </div>

    <template v-if="agent">
      <el-card shadow="never">
        <div class="title-row">
          <span class="dot" :class="dotClass(agent.status)"></span>
          <h2>{{ agent.displayName }}</h2>
          <el-tag :type="tagType(agent.status)" effect="dark">{{ agent.statusLabel }}</el-tag>
          <el-tag v-if="agent.dispatchable" type="success" effect="plain" size="small">参与调度</el-tag>
          <el-tag v-else type="info" effect="plain" size="small">不参与调度</el-tag>
        </div>

        <el-descriptions :column="2" border size="small" style="margin-top: 16px">
          <el-descriptions-item label="Agent Key">{{ agent.agentKey }}</el-descriptions-item>
          <el-descriptions-item label="类型">{{ agent.agentType }}</el-descriptions-item>
          <el-descriptions-item label="版本">{{ agent.version || '—' }}</el-descriptions-item>
          <el-descriptions-item label="模型">{{ agent.model || '默认' }}</el-descriptions-item>
          <el-descriptions-item label="通信协议">{{ agent.protocol }}</el-descriptions-item>
          <el-descriptions-item label="认证状态">{{ authLabel(agent.authStatus) }}</el-descriptions-item>
          <el-descriptions-item label="可执行文件" :span="2"><code>{{ agent.executablePath }}</code></el-descriptions-item>
          <el-descriptions-item label="ACP 命令" :span="2"><code>{{ agent.acpCommand || '—' }}</code></el-descriptions-item>
          <el-descriptions-item label="工作目录" :span="2"><code>{{ agent.workDir || '—' }}</code></el-descriptions-item>
          <el-descriptions-item label="会话占用">{{ agent.currentSessions }} / {{ agent.maxConcurrency }}</el-descriptions-item>
          <el-descriptions-item label="成功率">
            {{ agent.successRate === null ? '暂无数据' : agent.successRate + '%' }}
            （成功 {{ agent.successCount }} / 失败 {{ agent.failCount }}）
          </el-descriptions-item>
          <el-descriptions-item label="最近检查">{{ fmt(agent.lastCheckedAt) }}</el-descriptions-item>
          <el-descriptions-item label="最近心跳">{{ fmt(agent.lastHeartbeatAt) }}</el-descriptions-item>
        </el-descriptions>

        <el-alert v-if="agent.lastError" type="error" :closable="false" style="margin-top: 16px" :title="agent.lastError" />
      </el-card>

      <el-row :gutter="16" style="margin-top: 16px">
        <el-col :md="14">
          <el-card shadow="never">
            <template #header>
              <div class="card-head">
                <span>能力画像</span>
                <el-button text size="small" @click="$router.push('/agents/capabilities')">批量调整权重 →</el-button>
              </div>
            </template>
            <el-table :data="agent.capabilities" size="small">
              <el-table-column prop="capabilityName" label="能力" />
              <el-table-column prop="capabilityCode" label="编码" width="140">
                <template #default="{ row }"><code class="code">{{ row.capabilityCode }}</code></template>
              </el-table-column>
              <el-table-column label="权重" width="220">
                <template #default="{ row }">
                  <el-slider
                    :model-value="row.weight"
                    :min="0" :max="100" :step="1" size="small"
                    @change="(v: number) => onWeight(row, v)"
                  />
                </template>
              </el-table-column>
              <el-table-column label="权重值" width="80" align="right">
                <template #default="{ row }">{{ row.weight }}</template>
              </el-table-column>
            </el-table>
            <div class="tip">权重是人工给定的初始画像，真实排序会结合历史成功率；拖动后立即保存。</div>
          </el-card>
        </el-col>

        <el-col :md="10">
          <el-card shadow="never">
            <template #header>状态变更历史</template>
            <el-timeline v-if="agent.history.length">
              <el-timeline-item
                v-for="h in agent.history" :key="h.id"
                :timestamp="fmt(h.createdAt)" placement="top"
                :type="tagType(h.toStatus)"
              >
                <div class="hist">
                  <el-tag size="small" :type="tagType(h.toStatus)">{{ h.toStatus }}</el-tag>
                  <span v-if="h.fromStatus" class="from">← {{ h.fromStatus }}</span>
                </div>
                <div v-if="h.reason" class="reason">{{ h.reason }}</div>
              </el-timeline-item>
            </el-timeline>
            <el-empty v-else description="暂无状态变更" :image-size="60" />
          </el-card>
        </el-col>
      </el-row>
    </template>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getAgent, healthCheck, updateWeight, type AgentView, type Capability, type StatusHistory } from '@/api/agent'

type AgentDetail = AgentView & { capabilities: Capability[]; history: StatusHistory[] }

const route = useRoute()
const agent = ref<AgentDetail | null>(null)
const loading = ref(false)
const checking = ref(false)

async function load() {
  loading.value = true
  try {
    agent.value = await getAgent(Number(route.params.id))
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onCheck() {
  if (!agent.value) return
  checking.value = true
  try {
    const r = await healthCheck(agent.value.id)
    ElMessage[r.status === 'ONLINE' ? 'success' : 'warning'](`检查结果：${r.status}`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    checking.value = false
  }
}

async function onWeight(row: Capability, v: number) {
  if (!agent.value) return
  try {
    await updateWeight(agent.value.id, row.id, v)
    row.weight = v
    ElMessage.success(`${row.capabilityName} 权重改为 ${v}`)
  } catch (e) {
    ElMessage.error((e as Error).message)
    await load()
  }
}

function fmt(s: string | null) {
  return s ? s.replace('T', ' ').slice(0, 19) : '—'
}
function tagType(s: string) {
  if (s === 'ONLINE') return 'success'
  if (s === 'BUSY' || s === 'UNAUTHENTICATED') return 'warning'
  if (s === 'ERROR' || s === 'OFFLINE') return 'danger'
  return 'info'
}
function dotClass(s: string) {
  return `dot-${tagType(s)}`
}
function authLabel(s: string) {
  return ({ AUTHENTICATED: '已认证', UNAUTHENTICATED: '未认证', UNKNOWN: '未知', NOT_REQUIRED: '无需认证' } as Record<string, string>)[s] ?? s
}

onMounted(load)
</script>

<style scoped>
.head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; }
.title-row { display: flex; align-items: center; gap: 10px; }
.title-row h2 { margin: 0; font-size: 18px; }
.card-head { display: flex; align-items: center; justify-content: space-between; }
.dot { width: 10px; height: 10px; border-radius: 50%; }
.dot-success { background: var(--success); }
.dot-warning { background: var(--warning); }
.dot-danger { background: var(--danger); }
.dot-info { background: var(--ink-500); }
code { background: var(--ink-100); padding: 1px 6px; border-radius: 3px; font-size: 12px; }
.code { font-size: 11px; }
.tip { color: var(--ink-500); font-size: 12px; margin-top: 10px; }
.hist { display: flex; align-items: center; gap: 6px; }
.from { color: var(--ink-500); font-size: 12px; }
.reason { color: var(--ink-600); font-size: 12px; margin-top: 4px; }
</style>
