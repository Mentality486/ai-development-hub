<template>
  <div v-loading="loading">
    <!-- 告警横幅：每条都带「该干什么」，否则它和背景噪音没区别 -->
    <el-alert
      v-for="(a, i) in alerts"
      :key="`${a.kind}-${i}`"
      :type="a.level === 'CRITICAL' ? 'error' : a.level === 'WARN' ? 'warning' : 'info'"
      :closable="false"
      show-icon
      style="margin-bottom: 8px"
    >
      <b>{{ a.message }}</b>
      <span class="alert-hint">{{ a.hint }}</span>
    </el-alert>

    <el-row :gutter="16">
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">Agent 总数</div>
          <div class="value">{{ data?.agents.total ?? '—' }}</div>
          <div class="sub">可接任务 {{ data?.agents.dispatchable ?? 0 }} 台</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">在线 Agent</div>
          <div class="value ok">{{ data?.agents.byStatus?.ONLINE ?? '—' }}</div>
          <div class="sub">未认证 {{ data?.agents.byStatus?.UNAUTHENTICATED ?? 0 }} 台</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">今日任务</div>
          <div class="value">{{ data?.tasks.today ?? '—' }}</div>
          <div class="sub">执行中 {{ data?.tasks.running ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card clickable" @click="$router.push('/wechat')">
          <div class="label">微信连接</div>
          <div class="value" :class="channelCls">{{ channelText }}</div>
          <div class="sub">今日收 {{ data?.channels.inboundToday ?? 0 }} · 发 {{ data?.channels.outboundToday ?? 0 }}</div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16">
      <el-col :md="12">
        <el-card shadow="never">
          <template #header>
            <div class="card-head">
              <span>待办</span>
              <el-button text size="small" @click="$router.push('/monitor')">运行监控 →</el-button>
            </div>
          </template>
          <div class="kv"><span>待审审批</span>
            <b :class="{ danger: (data?.approvals.pending ?? 0) > 0 }">{{ data?.approvals.pending ?? 0 }}</b>
          </div>
          <div class="kv"><span>其中高风险</span>
            <b :class="{ danger: (data?.approvals.critical ?? 0) > 0 }">{{ data?.approvals.critical ?? 0 }}</b>
          </div>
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
          <template #header>Agent 状态分布</template>
          <el-row :gutter="12">
            <el-col v-for="s in statusRows" :key="s.key" :xs="12" :sm="8">
              <div class="mini">
                <span class="dot" :class="s.cls"></span>
                <span class="mini-label">{{ s.label }}</span>
                <span class="mini-count">{{ s.count }}</span>
              </div>
            </el-col>
          </el-row>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div class="card-head">
          <span>最近任务</span>
          <el-button text size="small" @click="$router.push('/tasks')">全部任务 →</el-button>
        </div>
      </template>
      <el-table :data="data?.tasks.recent ?? []" size="small" empty-text="还没有任务">
        <el-table-column prop="task_no" label="编号" width="130" />
        <el-table-column prop="title" label="标题" min-width="200" show-overflow-tooltip />
        <el-table-column prop="status" label="状态" width="110" />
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
      指标全部来自后端真实接口 <code>GET /api/monitor/overview</code>，不填假数据。
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getOverview, type Alert, type Overview } from '@/api/monitor'

const data = ref<Overview | null>(null)
const loading = ref(false)

const alerts = computed<Alert[]>(() => data.value?.alerts ?? [])

const channelText = computed(() => {
  if (!data.value) return '—'
  const c = data.value.channels
  if (c.total === 0) return '未配置'
  return c.online > 0 ? '已连接' : '未登录'
})

const channelCls = computed(() => {
  if (!data.value) return ''
  return data.value.channels.online > 0 ? 'ok' : 'muted'
})

const STATUS_META: Array<{ key: string; label: string; cls: string }> = [
  { key: 'ONLINE', label: '在线', cls: 'dot-success' },
  { key: 'BUSY', label: '忙碌', cls: 'dot-warning' },
  { key: 'UNAUTHENTICATED', label: '未认证', cls: 'dot-warning' },
  { key: 'INSTALLED', label: '已安装', cls: 'dot-info' },
  { key: 'CONNECTABLE', label: '可连接', cls: 'dot-info' },
  { key: 'OFFLINE', label: '离线', cls: 'dot-danger' },
  { key: 'ERROR', label: '异常', cls: 'dot-danger' },
  { key: 'NOT_INSTALLED', label: '未安装', cls: 'dot-info' }
]

const statusRows = computed(() =>
  STATUS_META.map((s) => ({ ...s, count: data.value?.agents.byStatus?.[s.key] ?? 0 }))
)

onMounted(async () => {
  loading.value = true
  try {
    data.value = await getOverview()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
})
</script>

<style scoped>
.alert-hint { margin-left: 8px; font-size: 12px; opacity: 0.85; }
.stat-card { margin-bottom: 16px; }
.stat-card .label { color: #86909c; font-size: 13px; }
.stat-card .value { font-size: 28px; font-weight: 600; margin-top: 8px; }
.stat-card .value.ok { color: #00b42a; }
.stat-card .value.muted { color: #c9cdd4; font-size: 20px; }
.stat-card .sub { color: #a9aeb8; font-size: 12px; margin-top: 4px; }
.stat-card.clickable { cursor: pointer; }
.card-head { display: flex; align-items: center; justify-content: space-between; }
.kv { display: flex; justify-content: space-between; font-size: 13px; padding: 6px 0; color: #4e5969; }
.danger { color: #f53f3f; }
.mini { display: flex; align-items: center; gap: 6px; padding: 10px; background: #f7f8fa; border-radius: 6px; margin-bottom: 8px; }
.mini-label { color: #4e5969; font-size: 13px; flex: 1; }
.mini-count { font-weight: 600; }
.dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.dot-success { background: #00b42a; }
.dot-warning { background: #ff7d00; }
.dot-danger { background: #f53f3f; }
.dot-info { background: #86909c; }
.err { color: #f53f3f; font-size: 12px; }
.muted { color: #86909c; }
.tip { color: #86909c; font-size: 12px; margin-top: 16px; }
.tip code { background: #f2f3f5; padding: 1px 6px; border-radius: 3px; }
</style>
