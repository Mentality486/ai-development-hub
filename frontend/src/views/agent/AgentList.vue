<template>
  <div>
    <!-- 顶部：一行字说清现在几台能用，外加一个"全部检查"按钮 -->
    <div class="bar">
      <div class="bar-left">
        <el-tag v-for="s in summaryTags" :key="s.label" :type="s.type" effect="light" round>
          {{ s.label }} {{ s.count }}
        </el-tag>
        <span class="hint">可接任务 {{ summary?.dispatchable ?? 0 }} / {{ summary?.total ?? 0 }} 台</span>
      </div>
      <el-button type="primary" :loading="discovering" @click="onDiscover">
        {{ discovering ? '检查中…' : '全部检查' }}
      </el-button>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
      title="这里的状态是实测出来的，不是看文件在不在：先确认能在本机跑起来，再拉起 ACP 会话，最后真发一条 prompt 看有没有回答。只有「在线」才会被派活。"
    />

    <el-row :gutter="16" v-loading="loading">
      <el-col v-for="a in agents" :key="a.id" :xs="24" :sm="24" :md="12" :lg="8">
        <el-card class="agent-card" :class="{ disabled: !a.enabled }" shadow="hover">
          <template #header>
            <div class="card-head">
              <div class="name">
                <span class="dot" :class="dotClass(a)"></span>
                <b>{{ a.displayName }}</b>
                <el-tag :type="tagType(a)" size="small" effect="dark">{{ a.statusLabel }}</el-tag>
              </div>
              <el-button text size="small" :loading="checking === a.id" @click="onHealthCheck(a)">
                检查
              </el-button>
            </div>
          </template>

          <div class="kv"><span>版本</span><code>{{ a.version || '—' }}</code></div>
          <div class="kv"><span>认证</span>
            <span :class="a.authStatus === 'AUTHENTICATED' ? 'ok' : 'warn'">
              {{ authLabel(a.authStatus) }}
            </span>
          </div>
          <!-- 模型：直接在下拉框里换，换完立刻重建进程。不跳页面、不点保存。
               注意 model-value 用哨兵值 '__default__' 而不是 ''：
               Element Plus 把空字符串当作"没选"，会显示 Select 占位符而不是
               「跟随默认」那一项的文案，看起来像没配模型。 -->
          <div class="kv">
            <span>模型</span>
            <el-select
              :model-value="a.modelOverride ?? DEFAULT_SENTINEL"
              size="small"
              style="width: 170px"
              :loading="switching === a.id"
              :disabled="switching === a.id"
              @change="(v: string) => onSwitchModel(a, v)"
            >
              <el-option :value="DEFAULT_SENTINEL" :label="`跟随默认（${defaultModel}）`" />
              <el-option
                v-for="m in modelOptions"
                :key="m.modelId"
                :value="m.modelId"
                :label="m.displayName"
              />
            </el-select>
            <el-tooltip
              v-if="a.modelOverride"
              content="已单独指定，点下拉选「跟随默认」可恢复"
              placement="top"
            >
              <span class="tiny">已指定</span>
            </el-tooltip>
          </div>
          <div class="kv"><span>协议</span><code>{{ a.protocol }}</code></div>
          <div class="kv"><span>会话</span>
            <span>{{ a.currentSessions }} / {{ a.maxConcurrency }}</span>
            <el-progress
              :percentage="Math.min(100, Math.round((a.currentSessions / Math.max(1, a.maxConcurrency)) * 100))"
              :show-text="false"
              :stroke-width="4"
              style="width: 80px; margin-left: 8px"
            />
          </div>
          <div class="kv"><span>成功率</span>
            <span>{{ a.successRate === null ? '暂无数据' : a.successRate + '%' }}</span>
            <span class="tiny">（成功 {{ a.successCount }} / 失败 {{ a.failCount }}）</span>
          </div>

          <el-divider style="margin: 12px 0" />

          <div class="path" :title="a.executablePath">{{ a.executablePath }}</div>
          <div v-if="a.acpCommand" class="path" :title="a.acpCommand">ACP: {{ a.acpCommand }}</div>

          <el-alert
            v-if="a.lastError"
            type="error"
            :closable="false"
            style="margin-top: 10px"
            :title="a.lastError"
          />
          <div v-if="a.lastCheckedAt" class="tiny" style="margin-top: 10px">
            最近检查 {{ a.lastCheckedAt.replace('T', ' ').slice(0, 19) }}
          </div>

          <div class="actions">
            <el-button size="small" @click="$router.push(`/agents/${a.id}`)">详情</el-button>
            <el-button size="small" :type="a.enabled ? 'danger' : 'success'" plain @click="onToggle(a)">
              {{ a.enabled ? '停用' : '重新上线' }}
            </el-button>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 检查结果抽屉：把三级探测的取证链原样展示，解释"为什么是这个状态" -->
    <el-drawer v-model="drawer" title="检查结果" size="480px">
      <div v-if="outcome">
        <div class="kv"><span>Agent</span><b>{{ outcome.agentKey }}</b></div>
        <div class="kv"><span>结论</span><el-tag :type="tagType(outcome.status)">{{ outcome.status }}</el-tag></div>
        <el-divider />
        <div class="checks">
          <div v-for="(c, i) in outcome.checks" :key="i" class="check-line">
            <span class="idx">{{ i + 1 }}</span><span>{{ c }}</span>
          </div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listAgents, discoverAgents, healthCheck, setAgentEnabled, listModelOptions, setAgentModel,
  type AgentView, type AgentSummary, type DiscoveryOutcome, type ModelOption
} from '@/api/agent'

const agents = ref<AgentView[]>([])
const summary = ref<AgentSummary | null>(null)
const loading = ref(false)
const discovering = ref(false)
const checking = ref<number | null>(null)
const switching = ref<number | null>(null)
const drawer = ref(false)
const outcome = ref<DiscoveryOutcome | null>(null)
const modelOptions = ref<ModelOption[]>([])
const defaultModel = ref('')
/**
 * 下拉框里代表"跟随全局默认"的哨兵值。
 *
 * 为什么不用空字符串：Element Plus 把 `''` 当作"没有选择"，会显示占位符
 * 而不是「跟随默认（xxx）」那一行的文案，看起来像这个 Agent 没配模型。
 */
const DEFAULT_SENTINEL = '__default__'

const summaryTags = computed(() => {
  const b = summary.value?.byStatus ?? {}
  return [
    { label: '在线', count: b.ONLINE ?? 0, type: 'success' as const },
    { label: '未认证', count: b.UNAUTHENTICATED ?? 0, type: 'warning' as const },
    { label: '已安装', count: b.INSTALLED ?? 0, type: 'info' as const },
    { label: '异常', count: (b.ERROR ?? 0) + (b.OFFLINE ?? 0), type: 'danger' as const }
  ].filter((t) => t.count > 0)
})

async function load() {
  loading.value = true
  try {
    const data = await listAgents()
    agents.value = data.items
    summary.value = data.summary
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onDiscover() {
  discovering.value = true
  try {
    const results = await discoverAgents()
    ElMessage.success(`检查完成：${results.filter((r) => r.status === 'ONLINE').length} 台在线`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    discovering.value = false
  }
}

async function onHealthCheck(a: AgentView) {
  checking.value = a.id
  try {
    outcome.value = await healthCheck(a.id)
    drawer.value = true
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    checking.value = null
  }
}

async function onToggle(a: AgentView) {
  const next = !a.enabled
  try {
    await ElMessageBox.confirm(
      next
        ? `重新上线会立刻做一次健康检查，通过后「${a.displayName}」重新参与调度。`
        : `停用后「${a.displayName}」不会再被派活，正在跑的进程会被回收。`,
      next ? '重新上线' : '停用 Agent',
      { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' }
    )
    const r = await setAgentEnabled(a.id, next)
    if (next) {
      if (r.status === 'ONLINE') {
        ElMessage.success(`${a.displayName} 已重新上线`)
      } else {
        // 启用成功但检查没过：必须说清楚卡在哪，否则用户以为已经能用了
        ElMessage.warning({
          message: `已启用，但检查未通过：${r.error ?? r.status ?? '未知原因'}`,
          duration: 6000
        })
      }
    } else {
      ElMessage.success('已停用')
    }
    await load()
  } catch {
    // 用户取消
  }
}

/** 换模型：下拉一改就落库并重建进程，没有"保存"这一步。 */
async function onSwitchModel(a: AgentView, value: string) {
  // 哨兵值代表"跟随全局默认"，要翻译成 null 传给后端
  const target = value === DEFAULT_SENTINEL ? null : value
  switching.value = a.id
  try {
    const r = await setAgentModel(a.id, target)
    ElMessage.success(`${a.displayName} 已切到 ${r.model}，下次执行生效`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
    await load() // 失败时把下拉框的显示回滚成库里的真值
  } finally {
    switching.value = null
  }
}

/** 状态到颜色。同时接受状态字符串（检查抽屉里用）和整个 AgentView（卡片上用）。 */
function statusOf(s: string | AgentView): string {
  return typeof s === 'string' ? s : s.status
}
function tagType(s: string | AgentView) {
  const st = statusOf(s)
  if (st === 'ONLINE') return 'success'
  if (st === 'BUSY') return 'warning'
  if (st === 'UNAUTHENTICATED') return 'warning'
  if (st === 'ERROR' || st === 'OFFLINE') return 'danger'
  return 'info'
}
function dotClass(s: string | AgentView) {
  if (typeof s !== 'string' && !s.enabled) return 'dot-disabled'
  return `dot-${tagType(s)}`
}
function authLabel(s: string) {
  return { AUTHENTICATED: '已认证', UNAUTHENTICATED: '未认证', UNKNOWN: '未知', NOT_REQUIRED: '无需认证' }[s] ?? s
}

onMounted(async () => {
  try {
    const m = await listModelOptions()
    modelOptions.value = m.items
    defaultModel.value = m.defaultModel
  } catch {
    // 模型清单拿不到不影响看 Agent 状态，静默降级
  }
  await load()
})
</script>

<style scoped>
.bar { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; gap: 12px; flex-wrap: wrap; }
.bar-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.hint { color: var(--ink-500); font-size: 13px; }
.agent-card { margin-bottom: 16px; }
.agent-card.disabled { opacity: 0.6; }
.card-head { display: flex; align-items: center; justify-content: space-between; }
.name { display: flex; align-items: center; gap: 8px; }
.dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.dot-success { background: var(--success); }
.dot-warning { background: var(--warning); }
.dot-danger { background: var(--danger); }
.dot-info { background: var(--ink-500); }
.dot-disabled { background: var(--ink-300); }
.kv { display: flex; align-items: center; gap: 8px; font-size: 13px; color: var(--ink-600); margin-bottom: 6px; }
.kv > span:first-child { color: var(--ink-500); min-width: 44px; }
.kv code { background: var(--ink-100); padding: 1px 6px; border-radius: 3px; font-size: 12px; }
.tiny { color: var(--ink-400); font-size: 12px; }
.path { font-family: ui-monospace, Menlo, monospace; font-size: 11px; color: var(--ink-500); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.actions { display: flex; gap: 8px; margin-top: 12px; }
.ok { color: var(--success); }
.warn { color: var(--warning); }
.checks { font-size: 13px; line-height: 1.9; }
.check-line { display: flex; gap: 8px; }
.idx { color: var(--brand-500); font-weight: 600; flex: 0 0 16px; }
</style>
