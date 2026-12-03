<template>
  <el-container class="layout">
    <el-aside width="220px">
      <div class="logo">🤖 AI 研发中枢</div>
      <el-menu :default-active="route.path" router background-color="#1d2129" text-color="#c9cdd4" active-text-color="#409eff">
        <el-menu-item index="/dashboard"><el-icon><DataBoard /></el-icon>系统首页</el-menu-item>
        <el-menu-item index="/chat"><el-icon><ChatDotRound /></el-icon>跟小明说话</el-menu-item>
        <el-menu-item index="/identity"><el-icon><Avatar /></el-icon>AI 身份</el-menu-item>
        <el-menu-item index="/agents"><el-icon><Cpu /></el-icon>Agent 管理</el-menu-item>
        <el-menu-item index="/agents/console"><el-icon><VideoPlay /></el-icon>执行台</el-menu-item>
        <el-menu-item index="/agents/capabilities"><el-icon><SetUp /></el-icon>能力配置</el-menu-item>
        <el-menu-item index="/tasks"><el-icon><Tickets /></el-icon>任务管理</el-menu-item>
        <el-menu-item index="/projects"><el-icon><Folder /></el-icon>项目管理</el-menu-item>
        <el-menu-item index="/wechat"><el-icon><ChatLineRound /></el-icon>微信连接</el-menu-item>
        <el-menu-item index="/approvals"><el-icon><Stamp /></el-icon>审批中心</el-menu-item>
        <el-menu-item index="/memories"><el-icon><Collection /></el-icon>记忆管理</el-menu-item>
        <el-menu-item index="/monitor"><el-icon><TrendCharts /></el-icon>运行监控</el-menu-item>
        <el-menu-item index="/usage"><el-icon><Coin /></el-icon>Token 用量</el-menu-item>
        <el-menu-item index="/dispatch-rules"><el-icon><SetUp /></el-icon>调度规则</el-menu-item>
        <el-menu-item index="/system-config"><el-icon><Setting /></el-icon>系统配置</el-menu-item>
        <el-menu-item index="/audit"><el-icon><Document /></el-icon>操作日志</el-menu-item>
        <el-menu-item v-if="auth.can('user:view')" index="/users"><el-icon><UserFilled /></el-icon>用户与角色</el-menu-item>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header>
        <span>{{ (route.meta.title as string) || 'AI 研发中枢' }}</span>
        <div class="header-right">
          <el-tag v-if="auth.roleCodes.length" size="small" effect="plain" type="info">
            {{ roleText }}
          </el-tag>
          <span>{{ auth.username }}</span>
          <el-button text @click="logout">退出</el-button>
        </div>
      </el-header>
      <el-main><router-view /></el-main>
    </el-container>

    <!--
      还在用初始密码时必须先改。
      放在 Layout 而不是登录页：登录后才有令牌能调改密接口，
      而且用 :close-on-click-modal="false" + 隐藏关闭按钮，让人绕不过去。
    -->
    <el-dialog
      v-model="forcePwd"
      title="请先改掉初始密码"
      width="440px"
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      :show-close="false"
    >
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="你正在使用管理员给的初始密码"
        description="这个密码管理员知道。改掉之后才能继续使用。"
        style="margin-bottom: 14px"
      />
      <el-form label-width="80px">
        <el-form-item label="原密码">
          <el-input v-model="pwdForm.oldPwd" type="password" show-password />
        </el-form-item>
        <el-form-item label="新密码">
          <el-input v-model="pwdForm.newPwd" type="password" show-password placeholder="至少 6 位，不能全是数字" />
        </el-form-item>
        <el-form-item label="再输一次">
          <el-input v-model="pwdForm.confirm" type="password" show-password />
        </el-form-item>
      </el-form>
      <el-alert v-if="pwdError" :title="pwdError" type="error" :closable="false" show-icon />
      <template #footer>
        <el-button text @click="logout">先退出</el-button>
        <el-button type="primary" :loading="pwdLoading" @click="submitPwd">改好继续</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { DataBoard, Cpu, SetUp, Setting, Tickets, Folder, VideoPlay, ChatDotRound, ChatLineRound, Stamp, Collection, TrendCharts, Document, UserFilled, Avatar, Coin } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { changeOwnPassword } from '@/api/user'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const ROLE_NAMES: Record<string, string> = {
  ADMIN: '管理员', OPERATOR: '操作员', VIEWER: '只读'
}
const roleText = computed(() => auth.roleCodes.map((c) => ROLE_NAMES[c] || c).join(' / '))

// ---------------------------------------------------------------- 强制改密
const forcePwd = ref(false)
const pwdLoading = ref(false)
const pwdError = ref('')
const pwdForm = reactive({ oldPwd: '', newPwd: '', confirm: '' })

// 权限清单可能在 Layout 挂载之后才拉回来，所以用 watch 而不是 onMounted。
watch(
  () => auth.mustChangePassword,
  (v) => {
    if (v) forcePwd.value = true
  },
  { immediate: true }
)

async function submitPwd() {
  pwdError.value = ''
  if (pwdForm.newPwd !== pwdForm.confirm) {
    pwdError.value = '两次输入的新密码不一样'
    return
  }
  pwdLoading.value = true
  try {
    await changeOwnPassword(pwdForm.oldPwd, pwdForm.newPwd)
    auth.mustChangePassword = false
    forcePwd.value = false
    pwdForm.oldPwd = pwdForm.newPwd = pwdForm.confirm = ''
    ElMessage.success('密码已更新')
  } catch (e) {
    pwdError.value = (e as Error).message
  } finally {
    pwdLoading.value = false
  }
}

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
