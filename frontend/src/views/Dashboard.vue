<template>
  <div v-loading="loading">
    <el-row :gutter="16">
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">Agent 总数</div>
          <div class="value">{{ summary?.total ?? '—' }}</div>
          <div class="sub">可接任务 {{ summary?.dispatchable ?? 0 }} 台</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">在线 Agent</div>
          <div class="value ok">{{ summary?.byStatus?.ONLINE ?? '—' }}</div>
          <div class="sub">未认证 {{ summary?.byStatus?.UNAUTHENTICATED ?? 0 }} 台</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">会话占用</div>
          <div class="value">{{ summary ? `${summary.currentSessions}/${summary.maxSessions}` : '—' }}</div>
          <div class="sub">当前执行中的 Agent 会话</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="stat-card">
          <div class="label">微信连接</div>
          <div class="value muted">未接入</div>
          <div class="sub">第六阶段部署 WeClaw</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div class="card-head">
          <span>Agent 状态分布</span>
          <el-button text size="small" @click="$router.push('/agents')">去 Agent 管理 →</el-button>
        </div>
      </template>
      <el-row :gutter="12">
        <el-col v-for="s in statusRows" :key="s.key" :xs="12" :sm="6" :md="4">
          <div class="mini">
            <span class="dot" :class="s.cls"></span>
            <span class="mini-label">{{ s.label }}</span>
            <span class="mini-count">{{ s.count }}</span>
          </div>
        </el-col>
      </el-row>
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>当前阶段</template>
      <el-steps :active="2" align-center>
        <el-step title="第一阶段" description="基础工程 · 登录 · 数据库" status="success" />
        <el-step title="第二阶段" description="Agent 注册中心（进行中）" status="process" />
        <el-step title="第三阶段" description="ACP 通信 · 单 Agent 执行" />
        <el-step title="第四阶段" description="任务调度中心" />
      </el-steps>
      <div class="tip">
        指标全部来自后端真实接口 <code>GET /api/agents</code>；任务与项目相关指标在对应阶段接入后才会显示，在此之前不填假数据。
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { listAgents, type AgentSummary } from '@/api/agent'

const summary = ref<AgentSummary | null>(null)
const loading = ref(false)

const STATUS_META: Array<{ key: string; label: string; cls: string }> = [
  { key: 'ONLINE', label: '在线', cls: 'dot-success' },
  { key: 'BUSY', label: '忙碌', cls: 'dot-warning' },
  { key: 'UNAUTHENTICATED', label: '未认证', cls: 'dot-warning' },
  { key: 'INSTALLED', label: '已安装', cls: 'dot-info' },
  { key: 'OFFLINE', label: '离线', cls: 'dot-danger' },
  { key: 'ERROR', label: '异常', cls: 'dot-danger' }
]

const statusRows = computed(() =>
  STATUS_META.map((s) => ({ ...s, count: summary.value?.byStatus?.[s.key] ?? 0 }))
)

onMounted(async () => {
  loading.value = true
  try {
    const data = await listAgents()
    summary.value = data.summary
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
})
</script>

<style scoped>
.stat-card { margin-bottom: 16px; }
.stat-card .label { color: #86909c; font-size: 13px; }
.stat-card .value { font-size: 28px; font-weight: 600; margin-top: 8px; }
.stat-card .value.ok { color: #00b42a; }
.stat-card .value.muted { color: #c9cdd4; font-size: 20px; }
.stat-card .sub { color: #a9aeb8; font-size: 12px; margin-top: 4px; }
.card-head { display: flex; align-items: center; justify-content: space-between; }
.mini { display: flex; align-items: center; gap: 6px; padding: 10px; background: #f7f8fa; border-radius: 6px; margin-bottom: 8px; }
.mini-label { color: #4e5969; font-size: 13px; flex: 1; }
.mini-count { font-weight: 600; }
.dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.dot-success { background: #00b42a; }
.dot-warning { background: #ff7d00; }
.dot-danger { background: #f53f3f; }
.dot-info { background: #86909c; }
.tip { color: #86909c; font-size: 12px; margin-top: 16px; }
.tip code { background: #f2f3f5; padding: 1px 6px; border-radius: 3px; }
</style>
