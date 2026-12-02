<template>
  <el-container class="layout">
    <el-aside width="220px">
      <div class="logo">🤖 AI 研发中枢</div>
      <el-menu :default-active="route.path" router background-color="#1d2129" text-color="#c9cdd4" active-text-color="#409eff">
        <el-menu-item index="/dashboard"><el-icon><DataBoard /></el-icon>系统首页</el-menu-item>
        <el-menu-item index="/chat"><el-icon><ChatDotRound /></el-icon>跟小明说话</el-menu-item>
        <el-menu-item index="/agents"><el-icon><Cpu /></el-icon>Agent 管理</el-menu-item>
        <el-menu-item index="/agents/console"><el-icon><VideoPlay /></el-icon>执行台</el-menu-item>
        <el-menu-item index="/agents/capabilities"><el-icon><SetUp /></el-icon>能力配置</el-menu-item>
        <el-menu-item index="/tasks"><el-icon><Tickets /></el-icon>任务管理</el-menu-item>
        <el-menu-item index="/projects"><el-icon><Folder /></el-icon>项目管理</el-menu-item>
        <el-menu-item index="/wechat"><el-icon><ChatLineRound /></el-icon>微信连接</el-menu-item>
        <el-menu-item index="/approvals"><el-icon><Stamp /></el-icon>审批中心</el-menu-item>
        <el-menu-item index="/memories"><el-icon><Collection /></el-icon>记忆管理</el-menu-item>
        <el-menu-item index="/monitor"><el-icon><TrendCharts /></el-icon>运行监控</el-menu-item>
        <el-menu-item index="/dispatch-rules"><el-icon><SetUp /></el-icon>调度规则</el-menu-item>
        <el-menu-item index="/audit"><el-icon><Document /></el-icon>操作日志</el-menu-item>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header>
        <span>{{ (route.meta.title as string) || 'AI 研发中枢' }}</span>
        <div class="header-right">
          <span>{{ auth.username }}</span>
          <el-button text @click="logout">退出</el-button>
        </div>
      </el-header>
      <el-main><router-view /></el-main>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
import { DataBoard, Cpu, SetUp, Tickets, Folder, VideoPlay, ChatDotRound, ChatLineRound, Stamp, Collection, TrendCharts, Document } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

function logout() {
  auth.logout()
  router.push('/login')
}
</script>

<style scoped>
.layout { height: 100%; }
.el-aside { background: #1d2129; }
.logo { height: 60px; line-height: 60px; text-align: center; color: #fff; font-weight: bold; font-size: 16px; border-bottom: 1px solid #30353d; }
.el-header { background: #fff; display: flex; align-items: center; justify-content: space-between; border-bottom: 1px solid #e5e6eb; }
.header-right { display: flex; align-items: center; gap: 12px; }
.el-main { background: #f5f7fa; padding: 20px; }
</style>
