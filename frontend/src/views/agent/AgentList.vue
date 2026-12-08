<template>
  <div class="page">
    <!-- 顶部：一行字说清现在几台能用，外加一个"全部检查"按钮 -->
    <div class="bar">
      <div class="bar__left">
        <span v-for="s in summaryTags" :key="s.label" class="chip chip--static">
          <i class="chip__dot" :class="'is-' + s.tone" />{{ s.label }}<b class="n">{{ s.count }}</b>
        </span>
        <span class="bar__hint">可接任务 {{ summary?.dispatchable ?? 0 }} / {{ summary?.total ?? 0 }} 台</span>
      </div>
      <el-button type="primary" :loading="discovering" @click="onDiscover">
        {{ discovering ? '检查中…' : '全部检查' }}
      </el-button>
    </div>

    <p class="note">
      这里的状态是<b>实测出来的</b>，不是看文件在不在：先确认能在本机跑起来，再拉起 ACP 会话，最后真发一条 prompt 看有没有回答。
      只有「在线」才会被派活。
    </p>

    <div v-loading="loading" class="grid">
      <article v-for="a in agents" :key="a.id" class="card" :class="{ 'is-off': !a.enabled }">        <header class="card__head">
          <div class="card__id">
            <span class="card__mark" :class="dotClass(a)">{{ initial(a.displayName) }}</span>
            <div class="card__names">
              <h3 class="card__name">{{ a.displayName }}</h3>
              <div class="card__meta">
                <span class="mono">{{ a.agentKey }}</span>
                <span class="pill" :class="'pill--' + toneOf(a)">{{ a.statusLabel }}</span>
              </div>
            </div>
          </div>
          <el-button text size="small" :loading="checking === a.id" @click="onHealthCheck(a)">检查</el-button>
        </header>

        <dl class="kv">
          <dt>版本</dt>
          <dd><code>{{ a.version || '—' }}</code></dd>
          <dt>认证</dt>
          <dd>
            <span class="auth" :class="'is-' + authTone(a.authStatus)">
              {{ authLabel(a.authStatus) }}
            </span>
          </dd>
          <dt>协议</dt>
          <dd><code>{{ a.protocol }}</code></dd>
        </dl>

        <!-- 模型：直接在下拉框里换，换完立刻重建进程。不跳页面、不点保存。
             注意 model-value 用哨兵值 '__default__' 而不是 ''：
             Element Plus 把空字符串当作"没选"，会显示 Select 占位符而不是
             「跟随默认」那一项的文案，看起来像没配模型。 -->
        <div class="row">
          <span class="row__lb">模型</span>
          <el-select
            :model-value="a.modelOverride ?? DEFAULT_SENTINEL"
            size="small"
            style="width: 100%"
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
        </div>
        <div v-if="a.modelOverride" class="row row--hint">
          <span class="tiny">已单独指定，选「跟随默认」可恢复</span>
        </div>

        <!-- 信任级别：决定这个 Agent 的哪些动作还需要人点一下。
             放在模型下面，是因为两者都属于"这个程序怎么被对待"，
             而它比模型更影响日常体验 —— 默认档下改代码、装依赖、起容器、
             合并回分支都不再问人，只有删文件和 push/部署会停一下。 -->
        <div class="row">
          <span class="row__lb">信任</span>
          <el-select
            :model-value="a.trustLevel"
            size="small"
            style="width: 100%"
            :loading="trustSaving === a.id"
            :disabled="trustSaving === a.id"
            @change="(v: string) => onTrustLevel(a, v)"
          >
            <el-option value="STRICT" label="严格 · 连装依赖、起容器都要人批" />
            <el-option value="STANDARD" label="标准 · 只批删文件与出仓库" />
            <el-option value="TRUSTED" label="信任 · 只批出仓库的动作" />
          </el-select>
        </div>
        <div class="row row--hint">
          <span class="tiny">{{ trustHint(a.trustLevel) }}</span>
        </div>

        <!-- 会话占用与成功率并排：两者都是"这台机器现在能不能用"的判据 -->
        <div class="load">
          <div class="load__item">
            <span class="load__lb">会话</span>
            <span class="load__v">
              {{ a.currentSessions }}<i>/{{ a.maxConcurrency }}</i>
            </span>
            <div class="load__track">
              <div
                class="load__fill"
                :class="{ 'is-full': a.currentSessions >= a.maxConcurrency }"
                :style="{ width: Math.min(100, Math.round((a.currentSessions / Math.max(1, a.maxConcurrency)) * 100)) + '%' }"
              />
            </div>
          </div>
          <div class="load__item">
            <span class="load__lb">成功率</span>
            <span class="load__v" :class="{ 'is-mute': a.successRate === null }">
              {{ a.successRate === null ? '—' : a.successRate + '%' }}
            </span>
            <span class="tiny">成 {{ a.successCount }} / 败 {{ a.failCount }}</span>
          </div>
        </div>

        <div class="path" :title="a.executablePath">{{ a.executablePath }}</div>
        <div v-if="a.acpCommand" class="path path--acp" :title="a.acpCommand">ACP: {{ a.acpCommand }}</div>

        <div v-if="a.lastError" class="notice notice--bad">{{ a.lastError }}</div>
        <div v-if="a.lastCheckedAt" class="stamp">最近检查 {{ fmtTimeSec(a.lastCheckedAt) }}</div>

        <footer class="card__foot">
          <el-button size="small" @click="$router.push(`/agents/${a.id}`)">详情</el-button>
          <el-button size="small" text :class="a.enabled ? 'danger-text' : 'ok-text'" @click="onToggle(a)">
            {{ a.enabled ? '停用' : '重新上线' }}
          </el-button>
        </footer>
      </article>

      <!-- 空的 grid 什么都不显示，看着像"加载失败"；说清是还没登记而不是没查到 -->
      <div v-if="!loading && !agents.length" class="blank">
        <div class="blank__mark">·</div>
        <div class="blank__title">还没有登记任何 Agent</div>
        <div class="blank__desc">
          点右上角「全部检查」让它去找本机装好的 Claude Code / Codex / OpenCode。
        </div>
      </div>
    </div>

    <!-- 检查结果抽屉：把三级探测的取证链原样展示，解释"为什么是这个状态" -->
    <el-drawer v-model="drawer" title="检查结果" size="460px">
      <div v-if="outcome" class="oc">
        <div class="oc__head">
          <span class="oc__key">{{ outcome.agentKey }}</span>
          <span class="pill" :class="'pill--' + toneOf(outcome.status)">{{ outcome.status }}</span>
        </div>
        <p class="oc__sub">
          三级探测依次执行：能不能跑起来 → ACP 会话能不能握手 → 真发一条 prompt 有没有回答。
          下面是从上到下的完整取证链。
        </p>
        <div class="checks">
          <div v-for="(c, i) in outcome.checks" :key="i" class="check">
            <span class="check__i">{{ i + 1 }}</span>
            <span class="check__t">{{ c }}</span>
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
  setAgentTrustLevel,
  type AgentView, type AgentSummary, type DiscoveryOutcome, type ModelOption
} from '@/api/agent'
import { fmtTimeSec } from '@/utils/time'

const agents = ref<AgentView[]>([])
const summary = ref<AgentSummary | null>(null)
const loading = ref(false)
const discovering = ref(false)
const checking = ref<number | null>(null)
const switching = ref<number | null>(null)
/** 正在改信任级别的 Agent id。信任级别不重建进程，但请求仍需防连点。 */
const trustSaving = ref<number | null>(null)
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
    { label: '在线', count: b.ONLINE ?? 0, tone: 'ok' },
    { label: '未认证', count: b.UNAUTHENTICATED ?? 0, tone: 'warn' },
    { label: '已安装', count: b.INSTALLED ?? 0, tone: 'mute' },
    { label: '异常', count: (b.ERROR ?? 0) + (b.OFFLINE ?? 0), tone: 'bad' }
  ].filter((t) => t.count > 0)
})

function initial(name: string): string {
  const s = (name || '').trim()
  return s ? s.slice(0, 1).toUpperCase() : '?'
}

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

/**
 * 改信任级别。
 *
 * 与换模型不同，这里**不需要重建进程**：信任级别不注入子进程，
 * 它在审批闸门查库的那一刻才被读取，所以改完立刻对下一次工具调用生效。
 *
 * 失败时不做回滚式 load：下拉框绑的是 `:model-value`（不是 v-model），
 * 没本地改过值，重新拉一遍列表反而会让用户看到一次无谓的闪动。
 */
async function onTrustLevel(a: AgentView, value: string) {
  trustSaving.value = a.id
  try {
    const r = await setAgentTrustLevel(a.id, value)
    ElMessage.success(`${a.displayName} 的信任级别已改为「${r.trustLevelLabel}」`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    trustSaving.value = null
  }
}

/** 信任级别下方的解释。说清"调高之后会少掉哪几道确认"，而不是只给一个档位名。 */
function trustHint(level: string): string {
  if (level === 'STRICT') return '删文件、起停容器、装依赖、出仓库的动作都会先问你'
  if (level === 'TRUSTED') return '只在 push / 部署 / 出仓库这类动作上问你，其余直接做'
  return '只批删文件和出仓库的动作；改代码、装依赖、起容器、合并回分支都直接做'
}

/** 状态 → 色调。同时接受状态字符串（检查抽屉里用）和整个 AgentView（卡片上用）。 */
function toneOf(s: string | AgentView): string {
  const st = typeof s === 'string' ? s : s.status
  if (st === 'ONLINE') return 'ok'
  if (st === 'BUSY') return 'warn'
  if (st === 'UNAUTHENTICATED') return 'warn'
  if (st === 'ERROR' || st === 'OFFLINE') return 'bad'
  return 'mute'
}

function dotClass(s: AgentView): string {
  if (!s.enabled) return 'is-off'
  return `is-${toneOf(s)}`
}

/**
 * 认证状态转中文。
 *
 * RELAYED 是后端 AgentProbe 在中转模式下给的值（"已切到 DeepSeek 中转，无需官方登录"）。
 * 它不是"认证成功"也不是"认证失败"——官方端点根本不参与，所以不给绿也不给黄，
 * 单独用品牌色标出来，避免被当成异常去排查。
 */
function authLabel(s: string) {
  const m: Record<string, string> = {
    AUTHENTICATED: '已认证',
    UNAUTHENTICATED: '未认证',
    RELAYED: '走中转',
    UNKNOWN: '未知',
    NOT_REQUIRED: '无需认证'
  }
  return m[s] ?? s
}

function authTone(s: string): string {
  if (s === 'AUTHENTICATED') return 'ok'
  if (s === 'RELAYED') return 'brand'
  if (s === 'NOT_REQUIRED') return 'mute'
  return 'warn'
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
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 工具条 */
.bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}
.bar__left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.bar__hint {
  margin-left: 6px;
  font-size: 11px;
  color: var(--ink-400);
}
.chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: var(--radius-full);
  border: 1px solid var(--border);
  background: var(--bg-surface);
  font-size: 11px;
  color: var(--ink-600);
}
.chip--static {
  pointer-events: none;
}
.chip__dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--ink-400);
}
.chip__dot.is-ok {
  background: var(--success);
}
.chip__dot.is-warn {
  background: var(--warning);
}
.chip__dot.is-bad {
  background: var(--danger);
}
.chip__dot.is-mute {
  background: var(--ink-300);
}
.n {
  font-weight: 600;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}

.note {
  margin: 0;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-600);
}
.note b {
  color: var(--ink-800);
}

/* ------------------------------------------------------------------ 网格 */
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: var(--space-3);
  align-items: start;
  min-height: 140px;
}

.card {
  display: flex;
  flex-direction: column;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4) var(--space-4);
  transition: border-color 0.12s;
}
.card:hover {
  border-color: var(--border-strong);
}
/* 停用态不整卡降透明度：那会让文字发灰难读。改为顶部一道虚线 + 名字变灰。 */
.card.is-off {
  background: var(--bg-subtle);
  border-style: dashed;
}
.card.is-off .card__name {
  color: var(--ink-500);
}
.card.is-off .card__mark {
  filter: grayscale(1);
}

.card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-2);
}
.card__id {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
}
.card__mark {
  flex: 0 0 32px;
  height: 32px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-sm);
  color: var(--bg-surface);
  font-size: var(--text-xs);
  font-weight: 600;
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
}
.card__mark.is-ok {
  background: linear-gradient(135deg, var(--success), var(--success-dark));
}
.card__mark.is-warn {
  background: linear-gradient(135deg, var(--warning), var(--warning-dark));
}
.card__mark.is-bad {
  background: linear-gradient(135deg, var(--danger), var(--danger-dark));
}
.card__mark.is-mute,
.card__mark.is-off {
  background: linear-gradient(135deg, var(--ink-300), var(--ink-400));
}
.card__names {
  min-width: 0;
}
.card__name {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
  line-height: 1.3;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.card__meta {
  display: flex;
  align-items: center;
  gap: 5px;
  margin-top: 3px;
}

/* ------------------------------------------------------------------ 键值 */
.kv {
  margin: var(--space-3) 0 0;
  display: grid;
  grid-template-columns: 34px minmax(0, 1fr);
  row-gap: 5px;
  column-gap: var(--space-2);
  font-size: 11px;
}
.kv dt {
  color: var(--ink-400);
}
.kv dd {
  margin: 0;
  min-width: 0;
  color: var(--ink-800);
}
.kv code {
  padding: 0 5px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-600);
}
.auth.is-ok {
  color: var(--success-dark);
}
.auth.is-warn {
  color: var(--warning-dark);
}
.auth.is-brand {
  color: var(--brand-600);
}
.auth.is-mute {
  color: var(--ink-400);
}

.row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-2);
}
.row__lb {
  flex: 0 0 34px;
  font-size: 11px;
  color: var(--ink-400);
}
.row--hint {
  margin-top: 3px;
  padding-left: 42px;
}

/* ------------------------------------------------------------------ 负载 */
.load {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-3);
  margin-top: var(--space-3);
  padding-top: var(--space-2);
  border-top: 1px dashed var(--border);
}
.load__item {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  min-width: 0;
}
.load__lb {
  font-size: 10px;
  color: var(--ink-400);
}
.load__v {
  font-size: var(--text-xs);
  font-weight: 650;
  color: var(--ink-800);
  font-variant-numeric: tabular-nums;
}
.load__v i {
  font-style: normal;
  font-weight: 400;
  font-size: 10px;
  color: var(--ink-400);
}
.load__v.is-mute {
  color: var(--ink-300);
}
.load__track {
  flex: 1 1 100%;
  height: 3px;
  border-radius: 2px;
  background: var(--ink-100);
  overflow: hidden;
}
.load__fill {
  height: 100%;
  border-radius: 2px;
  background: var(--brand-500);
  transition: width 0.3s;
}
.load__fill.is-full {
  background: var(--warning);
}

/* ------------------------------------------------------------------ 路径 */
.path {
  margin-top: var(--space-2);
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-400);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.path--acp {
  margin-top: 2px;
  color: var(--ink-300);
}
.stamp {
  margin-top: var(--space-2);
  font-size: 10px;
  color: var(--ink-300);
  font-variant-numeric: tabular-nums;
}

.notice {
  margin-top: var(--space-2);
  padding: 6px var(--space-2);
  border-radius: var(--radius-sm);
  font-size: 10px;
  line-height: 1.6;
  word-break: break-word;
}
.notice--bad {
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
  color: var(--danger-dark);
}

.card__foot {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
  padding-top: var(--space-2);
  border-top: 1px solid var(--border);
}

/* ------------------------------------------------------------------ 抽屉 */
.oc__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}
.oc__key {
  font-family: var(--font-mono);
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
}
.oc__sub {
  margin: var(--space-2) 0 var(--space-4);
  padding-bottom: var(--space-3);
  border-bottom: 1px dashed var(--border);
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-400);
}
.checks {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.check {
  display: flex;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  font-size: 11px;
  line-height: 1.7;
  color: var(--ink-700);
}
.check__i {
  flex: 0 0 16px;
  height: 16px;
  margin-top: 1px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--brand-50);
  color: var(--brand-600);
  font-size: 9px;
  font-weight: 600;
}
.check__t {
  word-break: break-word;
  min-width: 0;
}

/* ------------------------------------------------------------------ 小件 */
.pill {
  display: inline-block;
  font-size: 10px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-500);
  white-space: nowrap;
}
.pill--ok {
  background: var(--success-bg);
  color: var(--success-dark);
}
.pill--warn {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.pill--bad {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}

.mono {
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-400);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tiny {
  font-size: 10px;
  color: var(--ink-400);
}
.danger-text {
  color: var(--danger);
}
.ok-text {
  color: var(--success-dark);
}

@media (max-width: 900px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .load {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* 空状态要横跨整个 grid，否则会被压进 340px 的第一列 */
.blank {
  grid-column: 1 / -1;
  padding: var(--space-10) var(--space-4);
  text-align: center;
}
.blank__mark {
  width: 40px;
  height: 40px;
  margin: 0 auto var(--space-3);
  border-radius: var(--radius-full);
  background: var(--ink-100);
  color: var(--ink-400);
  font-size: 20px;
  line-height: 40px;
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
</style>
