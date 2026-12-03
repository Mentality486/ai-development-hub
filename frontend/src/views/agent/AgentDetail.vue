<template>
  <div v-loading="loading" class="page">
    <!-- 顶部：返回 + 身份摘要 + 检查按钮。身份摘要放这里而不是下面那张卡里，
         是因为滚到页面中间时还得知道"我现在看的是哪台"。 -->
    <div class="bar">
      <div class="bar__left">
        <el-button text size="small" class="back" @click="$router.push('/agents')">
          <el-icon><ArrowLeft /></el-icon>Agent 管理
        </el-button>
        <span class="sep">/</span>
        <template v-if="agent">
          <span class="card__mark" :class="'is-' + toneOf(agent.status)">{{ initial(agent.displayName) }}</span>
          <h2 class="bar__name">{{ agent.displayName }}</h2>
          <span class="pill" :class="'pill--' + toneOf(agent.status)">
            {{ agent.statusLabel }}
          </span>
          <span class="pill" :class="agent.dispatchable ? 'pill--ok' : 'pill--mute'">
            {{ agent.dispatchable ? '参与调度' : '不参与调度' }}
          </span>
        </template>
      </div>
      <el-button type="primary" size="small" :loading="checking" @click="onCheck">
        {{ checking ? '检查中…' : '重新检查' }}
      </el-button>
    </div>

    <template v-if="agent">
      <div v-if="agent.lastError" class="notice notice--bad">
        <b>最近一次错误</b>
        <span>{{ agent.lastError }}</span>
      </div>

      <div class="grid">
        <!-- 左栏 ------------------------------------------------------->
        <div class="col">
          <section class="panel">
            <header class="panel__head">
              <h3 class="panel__title">基本信息</h3>
              <span class="panel__sub">探测结果，不是配置项</span>
            </header>
            <dl class="kv">
              <dt>标识</dt>
              <dd><code>{{ agent.agentKey }}</code></dd>
              <dt>类型</dt>
              <dd>{{ agent.agentType }}</dd>
              <dt>版本</dt>
              <dd><code>{{ agent.version || '—' }}</code></dd>
              <dt>模型</dt>
              <dd>
                <code>{{ agent.model || agent.effectiveModel || '默认' }}</code>
                <span v-if="agent.modelOverride" class="pill pill--brand">已指定</span>
              </dd>
              <dt>协议</dt>
              <dd><code>{{ agent.protocol }}</code></dd>
              <dt>认证</dt>
              <dd>
                <span class="auth" :class="'is-' + authTone(agent.authStatus)">{{ authLabel(agent.authStatus) }}</span>
                <span v-if="agent.authMethod" class="tiny">· {{ agent.authMethod }}</span>
              </dd>
              <dt class="kv__wide">可执行</dt>
              <dd class="kv__wide"><span class="path">{{ agent.executablePath }}</span></dd>
              <dt class="kv__wide">ACP</dt>
              <dd class="kv__wide">
                <span class="path">{{ agent.acpCommand || '没有可用的适配器' }}</span>
              </dd>
              <dt class="kv__wide">工作目录</dt>
              <dd class="kv__wide"><span class="path">{{ agent.workDir || '未设置' }}</span></dd>
            </dl>
          </section>

          <section class="panel">
            <header class="panel__head">
              <h3 class="panel__title">能力画像</h3>
              <el-button text size="small" @click="$router.push('/agents/capabilities')">
                批量调整 <el-icon><ArrowRight /></el-icon>
              </el-button>
            </header>
            <div class="caps">
              <div v-for="c in agent.capabilities" :key="c.id" class="cap">
                <span class="cap__name">{{ c.capabilityName }}</span>
                <code class="cap__code">{{ c.capabilityCode }}</code>
                <div class="cap__slider">
                  <el-slider
                    :model-value="c.weight"
                    :min="0"
                    :max="100"
                    :step="1"
                    size="small"
                    :show-tooltip="false"
                    @change="(v: number) => onWeight(c, v)"
                  />
                </div>
                <span class="cap__val" :class="'is-' + levelTone(c.weight)">{{ c.weight }}</span>
              </div>
            </div>
            <p class="foot-note">
              权重是人工给定的初始画像，真实排序还会叠加历史成功率；
              拖动后立即保存，下一次派活就按新值算。
            </p>
          </section>
        </div>

        <!-- 右栏 ------------------------------------------------------->
        <div class="col">
          <section class="panel">
            <header class="panel__head">
              <h3 class="panel__title">运行状态</h3>
            </header>
            <div class="metrics">
              <div class="metric">
                <span class="metric__lb">会话占用</span>
                <span class="metric__v">{{ agent.currentSessions }}<i>/{{ agent.maxConcurrency }}</i></span>
                <div class="metric__track">
                  <div
                    class="metric__fill"
                    :class="{ 'is-full': agent.currentSessions >= agent.maxConcurrency }"
                    :style="{ width: pct + '%' }"
                  />
                </div>
              </div>
              <div class="metric">
                <span class="metric__lb">成功率</span>
                <span class="metric__v" :class="{ 'is-mute': agent.successRate === null }">
                  {{ agent.successRate === null ? '—' : agent.successRate + '%' }}
                </span>
                <span class="tiny">成 {{ agent.successCount }} · 败 {{ agent.failCount }}</span>
              </div>
            </div>
            <dl class="kv kv--tight">
              <dt>最近检查</dt>
              <dd>{{ fmtTimeSec(agent.lastCheckedAt) }}</dd>
              <dt>最近心跳</dt>
              <dd>{{ fmtTimeSec(agent.lastHeartbeatAt) }}</dd>
            </dl>
          </section>

          <section class="panel">
            <header class="panel__head">
              <h3 class="panel__title">状态变更</h3>
              <span class="panel__sub">{{ agent.history.length }} 条</span>
            </header>
            <div v-if="agent.history.length" class="hists">
              <div v-for="h in agent.history" :key="h.id" class="hist">
                <span class="hist__dot" :class="'is-' + toneOf(h.toStatus)" />
                <div class="hist__body">
                  <div class="hist__line">
                    <span v-if="h.fromStatus" class="hist__from">{{ statusText(h.fromStatus) }}</span>
                    <span v-if="h.fromStatus" class="hist__arrow">→</span>
                    <span class="hist__to">{{ statusText(h.toStatus) }}</span>
                    <span class="hist__time">{{ fmtTimeSec(h.createdAt) }}</span>
                  </div>
                  <p v-if="h.reason" class="hist__reason">{{ h.reason }}</p>
                </div>
              </div>
            </div>
            <div v-else class="blank">
              <span class="blank__mark">·</span>
              <p>还没有变更记录</p>
            </div>
          </section>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowLeft, ArrowRight } from '@element-plus/icons-vue'
import { getAgent, healthCheck, updateWeight, type AgentView, type Capability, type StatusHistory } from '@/api/agent'
import { fmtTimeSec } from '@/utils/time'

type AgentDetail = AgentView & { capabilities: Capability[]; history: StatusHistory[] }

const route = useRoute()
const agent = ref<AgentDetail | null>(null)
const loading = ref(false)
const checking = ref(false)

/** 会话占用百分比，单独算出来给进度条用。maxConcurrency 为 0 时按 1 算，避免除零。 */
const pct = computed(() => {
  const a = agent.value
  if (!a) return 0
  return Math.min(100, Math.round((a.currentSessions / Math.max(1, a.maxConcurrency)) * 100))
})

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
    ElMessage[r.status === 'ONLINE' ? 'success' : 'warning'](
      `检查结果：${statusText(r.status)}` + (r.error ? `（${r.error}）` : '')
    )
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
    await load() // 失败时按库里的值重画，别让滑块停在没存上的位置上
  }
}

function initial(name: string) {
  const s = (name || '').trim()
  return s ? s.slice(0, 1).toUpperCase() : '?'
}

/** 状态 → 色调。BUSY/UNAUTHENTICATED 是警告级，不是坏，别用红色。 */
function toneOf(s: string) {
  if (s === 'ONLINE' || s === 'SUCCESS') return 'ok'
  if (s === 'BUSY' || s === 'UNAUTHENTICATED') return 'warn'
  if (s === 'ERROR' || s === 'OFFLINE' || s === 'FAILED') return 'bad'
  return 'mute'
}

function statusText(s: string) {
  const m: Record<string, string> = {
    ONLINE: '在线',
    BUSY: '执行中',
    UNAUTHENTICATED: '未认证',
    INSTALLED: '已安装',
    OFFLINE: '离线',
    ERROR: '异常',
    DISABLED: '已停用',
    SUCCESS: '成功',
    FAILED: '失败'
  }
  return m[s] ?? s
}

function levelTone(w: number) {
  if (w >= 85) return 'high'
  if (w >= 40) return 'mid'
  return 'low'
}

/**
 * 认证状态转中文。RELAYED = 中转模式，官方端点不参与，
 * 既不算"认证成功"也不算"认证失败"，单独用品牌色标出来。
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

function authTone(s: string) {
  if (s === 'AUTHENTICATED') return 'ok'
  if (s === 'RELAYED') return 'brand'
  if (s === 'NOT_REQUIRED') return 'mute'
  return 'warn'
}

onMounted(load)
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 顶栏 */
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
  gap: var(--space-2);
  min-width: 0;
  flex-wrap: wrap;
}
.back {
  padding: 0 !important;
  color: var(--ink-500);
}
.back:hover {
  color: var(--brand-600);
}
.sep {
  color: var(--ink-300);
  font-size: var(--text-xs);
}
.bar__name {
  margin: 0;
  font-size: var(--text-lg);
  font-weight: 600;
  color: var(--ink-900);
  letter-spacing: -0.01em;
}
.card__mark {
  flex: 0 0 26px;
  height: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius-sm);
  color: var(--bg-surface);
  font-size: 11px;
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
.card__mark.is-mute {
  background: linear-gradient(135deg, var(--ink-300), var(--ink-400));
}

/* ------------------------------------------------------------------ 布局 */
.grid {
  display: grid;
  grid-template-columns: minmax(0, 1.65fr) minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}
.col {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  min-width: 0;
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
  padding-bottom: var(--space-2);
  border-bottom: 1px solid var(--border);
}
.panel__title {
  margin: 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__sub {
  font-size: 10px;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 键值 */
.kv {
  margin: 0;
  display: grid;
  grid-template-columns: 56px minmax(0, 1fr) 56px minmax(0, 1fr);
  row-gap: 7px;
  column-gap: var(--space-2);
  font-size: var(--text-xs);
}
.kv--tight {
  grid-template-columns: 56px minmax(0, 1fr);
  margin-top: var(--space-3);
  padding-top: var(--space-3);
  border-top: 1px dashed var(--border);
}
.kv dt {
  color: var(--ink-400);
  font-size: 11px;
}
.kv dd {
  margin: 0;
  min-width: 0;
  color: var(--ink-800);
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
/* 路径这类长内容占满整行，避免被挤成两行半 */
.kv__wide {
  grid-column: 1 / -1;
}
.kv__wide:not(dt) {
  margin-top: -2px;
}
.kv code {
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-700);
}
.path {
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-500);
  word-break: break-all;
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

/* ------------------------------------------------------------------ 能力 */
.caps {
  display: flex;
  flex-direction: column;
}
.cap {
  display: grid;
  grid-template-columns: 96px 108px minmax(0, 1fr) 34px;
  align-items: center;
  gap: var(--space-2);
  padding: 6px 0;
  border-bottom: 1px dashed var(--border);
}
.cap:last-child {
  border-bottom: none;
}
.cap__name {
  font-size: var(--text-xs);
  color: var(--ink-800);
}
.cap__code {
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-400);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cap__slider :deep(.el-slider) {
  --el-slider-height: 4px;
  --el-slider-button-size: 12px;
  height: 18px;
}
.cap__val {
  text-align: right;
  font-size: var(--text-xs);
  font-weight: 650;
  font-variant-numeric: tabular-nums;
}
.cap__val.is-high {
  color: var(--success-dark);
}
.cap__val.is-mid {
  color: var(--ink-700);
}
.cap__val.is-low {
  color: var(--ink-300);
}

.foot-note {
  margin: var(--space-3) 0 0;
  padding-top: var(--space-2);
  border-top: 1px solid var(--border);
  font-size: 10px;
  line-height: 1.7;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 指标 */
.metrics {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-3);
}
.metric {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.metric__lb {
  font-size: 10px;
  color: var(--ink-400);
}
.metric__v {
  font-size: var(--text-xl);
  font-weight: 650;
  color: var(--ink-900);
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
}
.metric__v i {
  font-style: normal;
  font-size: var(--text-xs);
  font-weight: 400;
  color: var(--ink-400);
}
.metric__v.is-mute {
  color: var(--ink-300);
}
.metric__track {
  height: 3px;
  border-radius: 2px;
  background: var(--ink-100);
  overflow: hidden;
  margin-top: 2px;
}
.metric__fill {
  height: 100%;
  border-radius: 2px;
  background: var(--brand-500);
  transition: width 0.3s;
}
.metric__fill.is-full {
  background: var(--warning);
}

/* ------------------------------------------------------------------ 历史 */
.hists {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  max-height: 420px;
  overflow-y: auto;
}
.hist {
  display: flex;
  gap: var(--space-2);
  position: relative;
}
/* 竖线：最后一个不画，否则会多出一截悬空 */
.hist:not(:last-child)::before {
  content: '';
  position: absolute;
  left: 3px;
  top: 12px;
  bottom: -12px;
  width: 1px;
  background: var(--border);
}
.hist__dot {
  flex: 0 0 7px;
  height: 7px;
  margin-top: 5px;
  border-radius: 50%;
  background: var(--ink-300);
  z-index: 1;
}
.hist__dot.is-ok {
  background: var(--success);
}
.hist__dot.is-warn {
  background: var(--warning);
}
.hist__dot.is-bad {
  background: var(--danger);
}
.hist__body {
  min-width: 0;
  flex: 1;
}
.hist__line {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.hist__from {
  font-size: 11px;
  color: var(--ink-400);
}
.hist__arrow {
  font-size: 10px;
  color: var(--ink-300);
}
.hist__to {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-800);
}
.hist__time {
  margin-left: auto;
  font-size: 10px;
  color: var(--ink-300);
  font-variant-numeric: tabular-nums;
}
.hist__reason {
  margin: 3px 0 0;
  font-size: 10px;
  line-height: 1.6;
  color: var(--ink-500);
  word-break: break-word;
}

/* ------------------------------------------------------------------ 空态 */
.blank {
  padding: var(--space-5) 0;
  text-align: center;
}
.blank__mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  color: var(--ink-300);
  font-size: var(--text-lg);
}
.blank p {
  margin: var(--space-2) 0 0;
  font-size: 11px;
  color: var(--ink-400);
}

/* ------------------------------------------------------------------ 小件 */
.notice {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: 11px;
  line-height: 1.7;
}
.notice--bad {
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
  color: var(--danger-dark);
}
.notice b {
  flex: 0 0 auto;
}
.notice span {
  word-break: break-word;
}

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
.pill--brand {
  background: var(--brand-50);
  color: var(--brand-600);
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}
.tiny {
  font-size: 10px;
  color: var(--ink-400);
}

@media (max-width: 1180px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 760px) {
  .kv {
    grid-template-columns: 56px minmax(0, 1fr);
  }
  .cap {
    grid-template-columns: 88px minmax(0, 1fr) 30px;
  }
  .cap__code {
    display: none;
  }
  .metrics {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
