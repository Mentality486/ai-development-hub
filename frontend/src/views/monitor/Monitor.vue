<template>
  <div v-loading="loading">
    <div class="bar">
      <span class="stamp" v-if="data">数据时间 {{ data.generatedAt }}</span>
      <el-button size="small" :loading="loading" @click="reload">刷新</el-button>
    </div>

    <!-- 告警横幅：按级别排序，每条都带「该干什么」 -->
    <template v-if="alerts.length">
      <el-alert
        v-for="(a, i) in alerts"
        :key="`${a.kind}-${i}`"
        :type="alertType(a.level)"
        :closable="false"
        show-icon
        style="margin-bottom: 8px"
      >
        <div class="alert-row">
          <div>
            <b>{{ a.message }}</b>
            <div class="alert-hint">{{ a.hint }}</div>
          </div>
          <el-tag size="small" :type="alertType(a.level)" effect="plain">{{ kindLabel(a.kind) }}</el-tag>
        </div>
      </el-alert>
    </template>
    <el-alert v-else-if="data" type="success" :closable="false" show-icon style="margin-bottom: 12px">
      没有发现异常。可接任务的 Agent {{ data.agents.dispatchable }} 台。
    </el-alert>

    <el-row :gutter="16">
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat">
          <div class="label">Agent</div>
          <div class="value">{{ data?.agents.total ?? '—' }}</div>
          <div class="sub">
            可接任务 <b>{{ data?.agents.dispatchable ?? 0 }}</b>
            <span class="sep">/</span> 在线 {{ data?.agents.byStatus?.ONLINE ?? 0 }}
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat">
          <div class="label">今日任务</div>
          <div class="value">{{ data?.tasks.today ?? '—' }}</div>
          <div class="sub">
            执行中 <b>{{ data?.tasks.running ?? 0 }}</b>
            <span class="sep">/</span> 排队 {{ data?.tasks.queued ?? 0 }}
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat">
          <div class="label">今日执行</div>
          <div class="value">{{ data?.runs.today ?? '—' }}</div>
          <div class="sub">
            失败 {{ data?.runs.failedToday ?? 0 }}
            <span class="sep">/</span> 空跑 {{ data?.runs.emptyOutputToday ?? 0 }}
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat clickable" @click="$router.push('/wechat')">
          <div class="label">微信</div>
          <div class="value" :class="channelCls">{{ channelText }}</div>
          <div class="sub">
            今日收发 {{ data?.channels.inboundToday ?? 0 }} / {{ data?.channels.outboundToday ?? 0 }}
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16" style="margin-top: 16px">
      <el-col :md="12">
        <el-card shadow="never">
          <template #header>
            <div class="card-head">
              <span>待办</span>
              <el-button v-if="(data?.approvals.pending ?? 0) > 0" text size="small" @click="$router.push('/approvals')">
                去审批中心 →
              </el-button>
            </div>
          </template>
          <div class="kv"><span>待审审批</span><b>{{ data?.approvals.pending ?? 0 }}</b></div>
          <div class="kv"><span>其中高风险</span>
            <b :class="{ danger: (data?.approvals.critical ?? 0) > 0 }">{{ data?.approvals.critical ?? 0 }}</b>
          </div>
          <div class="kv"><span>30 分钟内过期</span>
            <b :class="{ danger: (data?.approvals.expiringSoon ?? 0) > 0 }">{{ data?.approvals.expiringSoon ?? 0 }}</b>
          </div>
          <el-divider style="margin: 12px 0" />
          <div class="kv"><span>未回复的微信</span>
            <b :class="{ danger: (data?.channels.unansweredToday ?? 0) > 0 }">{{ data?.channels.unansweredToday ?? 0 }}</b>
          </div>
          <div class="kv"><span>记忆条数</span>
            <span>{{ data?.memory.active ?? 0 }} 生效 / {{ data?.memory.archived ?? 0 }} 归档</span>
          </div>
        </el-card>
      </el-col>

      <el-col :md="12">
        <el-card shadow="never">
          <template #header>近 7 天任务</template>
          <div class="spark">
            <div v-for="d in data?.tasks.daily ?? []" :key="d.day" class="spark-col">
              <div class="spark-bars">
                <div
                  class="bar-ok"
                  :style="{ height: height(d.success) }"
                  :title="`${d.day} 成功 ${d.success}`"
                ></div>
                <div
                  class="bar-bad"
                  :style="{ height: height(d.failed) }"
                  :title="`${d.day} 失败 ${d.failed}`"
                ></div>
              </div>
              <div class="spark-label">{{ d.day.slice(5) }}</div>
            </div>
          </div>
          <div class="legend">
            <span><i class="dot-ok"></i>成功</span>
            <span><i class="dot-bad"></i>失败</span>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div class="card-head">
          <span>各 Agent 今日表现</span>
          <el-button text size="small" @click="$router.push('/agents')">去 Agent 管理 →</el-button>
        </div>
      </template>
      <el-table :data="data?.agents.rows ?? []" size="small" empty-text="没有已注册的 Agent">
        <el-table-column prop="display_name" label="名称" min-width="130">
          <template #default="{ row }">
            <span>{{ row.display_name }}</span>
            <el-tag v-if="row.status === 'ERROR'" size="small" type="danger" style="margin-left: 6px">异常</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="110">
          <template #default="{ row }">
            <span class="dot-inline" :class="statusCls(row.status)"></span>{{ statusLabel(row.status) }}
          </template>
        </el-table-column>
        <el-table-column label="会话" width="90">
          <template #default="{ row }">
            {{ row.current_sessions ?? 0 }}/{{ row.max_concurrency ?? '—' }}
          </template>
        </el-table-column>
        <el-table-column label="模型" min-width="180">
          <template #default="{ row }">
            <code class="model">{{ row.model_override || row.model || '—' }}</code>
            <el-tag v-if="row.model_override" size="small" effect="plain" style="margin-left: 4px">指定</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最近错误" min-width="200">
          <template #default="{ row }">
            <span v-if="row.last_error" class="err" :title="row.last_error">{{ row.last_error }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>最近任务</template>
      <el-table :data="data?.tasks.recent ?? []" size="small" empty-text="还没有任务">
        <el-table-column prop="task_no" label="编号" width="130" />
        <el-table-column prop="title" label="标题" min-width="200" show-overflow-tooltip />
        <el-table-column prop="status" label="状态" width="110">
          <template #default="{ row }">
            <span class="dot-inline" :class="statusCls(row.status)"></span>{{ statusLabel(row.status) }}
          </template>
        </el-table-column>
        <el-table-column prop="complexity" label="复杂度" width="90" />
        <el-table-column label="错误" min-width="160">
          <template #default="{ row }">
            <span v-if="row.error_message" class="err" :title="row.error_message">{{ row.error_message }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$router.push(`/tasks/${row.task_no}`)">详情</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <div class="tip">
      指标全部来自 <code>GET /api/monitor/overview</code>，运行监控是只读的、不缓存任何状态 ——
      页面显示"3 个任务运行中"而实际早已挂掉，比不显示更糟。
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getOverview, type Alert, type AlertLevel, type Overview } from '@/api/monitor'

const data = ref<Overview | null>(null)
const loading = ref(false)

const alerts = computed<Alert[]>(() => data.value?.alerts ?? [])

const channelText = computed(() => {
  if (!data.value) return '—'
  const c = data.value.channels
  if (c.total === 0) return '未配置'
  if (c.online > 0) return '已连接'
  return '未登录'
})

const channelCls = computed(() => {
  if (!data.value) return ''
  if (data.value.channels.online > 0) return 'ok'
  return 'muted'
})

const STATUS_LABEL: Record<string, string> = {
  NOT_INSTALLED: '未安装',
  INSTALLED: '已安装',
  UNAUTHENTICATED: '未认证',
  CONNECTABLE: '可连接',
  ONLINE: '在线',
  BUSY: '忙碌',
  OFFLINE: '离线',
  ERROR: '异常',
  UNSUPPORTED: '不支持',
  CREATED: '已创建',
  ANALYZING: '分析中',
  WAITING_APPROVAL: '待审批',
  QUEUED: '排队中',
  RUNNING: '执行中',
  VERIFYING: '验收中',
  SUCCESS: '成功',
  FAILED: '失败',
  CANCELLED: '已取消',
  PAUSED: '已暂停'
}

const KIND_LABEL: Record<string, string> = {
  NO_AGENT: '无可用 Agent',
  NO_DISPATCHABLE: '无空闲 Agent',
  STUCK_TASK: '任务卡住',
  APPROVAL: '待审批',
  APPROVAL_EXPIRING: '审批将过期',
  AGENT_ERROR: 'Agent 异常',
  EMPTY_OUTPUT: '空执行',
  RUN_FAILURES: '执行失败',
  UNANSWERED: '消息未回复'
}

function statusLabel(s: string) {
  return STATUS_LABEL[s] ?? s
}

function kindLabel(k: string) {
  return KIND_LABEL[k] ?? k
}

/** 状态色：只区分「能干活 / 要人管 / 不可用」三档，细分没意义 */
function statusCls(s: string) {
  if (s === 'ONLINE' || s === 'SUCCESS') return 'ok'
  if (s === 'BUSY' || s === 'RUNNING' || s === 'QUEUED' || s === 'VERIFYING') return 'warn'
  if (s === 'ERROR' || s === 'FAILED' || s === 'OFFLINE' || s === 'CANCELLED') return 'bad'
  return 'info'
}

function alertType(l: AlertLevel) {
  if (l === 'CRITICAL') return 'error'
  if (l === 'WARN') return 'warning'
  return 'info'
}

/** 柱高按当日最大值归一，全 0 时不撑满 */
function height(v: number) {
  const daily = data.value?.tasks.daily ?? []
  const max = Math.max(1, ...daily.map((d) => d.total))
  return `${Math.max(2, Math.round((v / max) * 56))}px`
}

async function reload() {
  loading.value = true
  try {
    data.value = await getOverview()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

onMounted(reload)
</script>

<style scoped>
.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.stamp {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.stat .label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
.stat .value {
  font-size: 26px;
  font-weight: 600;
  margin: 6px 0 4px;
}
.stat .value.ok { color: var(--el-color-success); }
.stat .value.muted { color: var(--el-text-color-secondary); font-size: 20px; }
.stat .sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.stat.clickable { cursor: pointer; }
.sep { margin: 0 4px; opacity: 0.5; }
.alert-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.alert-hint {
  font-size: 12px;
  opacity: 0.85;
  margin-top: 2px;
}
.card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.kv {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  padding: 5px 0;
  color: var(--el-text-color-regular);
}
.danger { color: var(--el-color-danger); }
.spark {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  height: 90px;
}
.spark-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-end;
  height: 100%;
}
.spark-bars {
  display: flex;
  align-items: flex-end;
  gap: 3px;
  height: 60px;
}
.bar-ok { width: 12px; background: var(--el-color-success); border-radius: 2px 2px 0 0; min-height: 2px; }
.bar-bad { width: 12px; background: var(--el-color-danger); border-radius: 2px 2px 0 0; min-height: 2px; }
.spark-label {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  margin-top: 6px;
}
.legend {
  display: flex;
  gap: 16px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-top: 8px;
}
.dot-ok, .dot-bad {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 2px;
  margin-right: 4px;
}
.dot-ok { background: var(--el-color-success); }
.dot-bad { background: var(--el-color-danger); }
.dot-inline {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  margin-right: 6px;
  background: var(--el-color-info);
}
.dot-inline.ok { background: var(--el-color-success); }
.dot-inline.warn { background: var(--el-color-warning); }
.dot-inline.bad { background: var(--el-color-danger); }
.dot-inline.info { background: var(--el-color-info); }
.model { font-size: 12px; }
.err {
  color: var(--el-color-danger);
  font-size: 12px;
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.muted { color: var(--el-text-color-secondary); }
.tip {
  margin-top: 16px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.7;
}
</style>
