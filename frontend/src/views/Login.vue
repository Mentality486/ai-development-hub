<template>
  <div class="login">
    <!-- 左侧品牌区：大屏时给"这是什么"的答案，小屏隐藏 -->
    <aside class="login__aside">
      <div class="login__brand">
        <span class="login__mark">中</span>
        <div class="login__brand-text">
          <b>AI 研发中枢</b>
          <i>AI Development Hub</i>
        </div>
      </div>

      <div class="login__pitch">
        <h1>一句话派活，<br />回来看结果。</h1>
        <p>
          中枢 AI 负责拆解需求、挑选合适的执行 Agent、盯住执行过程，
          并在验收后把改动和证据摆到你面前。
        </p>
        <ul class="login__points">
          <li><b>微信就是入口</b>——在手机上发一条消息即可开始</li>
          <li><b>执行紧挨代码</b>——Agent 在真实仓库的独立工作树里干活</li>
          <li><b>危险动作要你点头</b>——push、合并、部署一律进审批</li>
        </ul>
      </div>

      <div class="login__foot">WSL Native · 本地化部署</div>
    </aside>

    <!-- 右侧表单区 -->
    <main class="login__main">
      <div class="login__form">
        <div class="login__form-head">
          <h2>登录</h2>
          <p>用你的成员账号进入驾驶舱</p>
        </div>

        <el-form :model="form" label-position="top" @keyup.enter="submit">
          <el-form-item label="用户名">
            <el-input
              v-model="form.username"
              placeholder="请输入用户名"
              :prefix-icon="User"
              size="large"
              autocomplete="username"
            />
          </el-form-item>
          <el-form-item label="密码">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入密码"
              :prefix-icon="Lock"
              size="large"
              show-password
              autocomplete="current-password"
            />
          </el-form-item>

          <el-alert
            v-if="error"
            :title="error"
            type="error"
            :closable="false"
            show-icon
            class="login__error"
          />

          <el-button
            type="primary"
            size="large"
            class="login__submit"
            :loading="loading"
            @click="submit"
          >
            {{ loading ? '正在验证…' : '登录' }}
          </el-button>
        </el-form>

        <p class="login__hint">
          首次登录后需要改掉管理员给的初始密码。
        </p>
      </div>
    </main>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { User, Lock } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'

const form = ref({ username: 'admin', password: '' })
const error = ref('')
const loading = ref(false)
const router = useRouter()
const auth = useAuthStore()

async function submit() {
  error.value = ''
  loading.value = true
  try {
    await auth.login(form.value.username, form.value.password)
    router.push('/dashboard')
  } catch (e: unknown) {
    error.value = e instanceof Error ? e.message : '登录失败'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login {
  height: 100%;
  display: grid;
  grid-template-columns: 1.05fr 1fr;
  background: var(--bg-surface);
}

/* ------------------------------------------------------------------ 左侧 */
.login__aside {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  padding: 44px 48px;
  color: var(--bg-surface);
  background:
    radial-gradient(900px 520px at 8% -10%, rgba(120, 160, 255, 0.42), transparent 62%),
    radial-gradient(720px 480px at 100% 108%, rgba(60, 96, 220, 0.5), transparent 58%),
    linear-gradient(150deg, #16224a 0%, #1e3a8a 46%, #24479e 100%);
  overflow: hidden;
}
/* 一层极淡的网格纹理，避免大色块太空 */
.login__aside::after {
  content: '';
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(255, 255, 255, 0.045) 1px, transparent 1px),
    linear-gradient(90deg, rgba(255, 255, 255, 0.045) 1px, transparent 1px);
  background-size: 44px 44px;
  mask-image: radial-gradient(circle at 30% 20%, #000 0%, transparent 78%);
  pointer-events: none;
}

.login__brand {
  display: flex;
  align-items: center;
  gap: 12px;
  position: relative;
  z-index: 1;
}
.login__mark {
  width: 40px;
  height: 40px;
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.96);
  color: var(--brand-700);
  font-size: 20px;
  font-weight: 700;
  display: grid;
  place-items: center;
  box-shadow: 0 6px 20px rgba(0, 0, 0, 0.22);
}
.login__brand-text {
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}
.login__brand-text b {
  font-size: 17px;
  letter-spacing: 0.01em;
}
.login__brand-text i {
  font-style: normal;
  font-size: 10px;
  letter-spacing: 0.14em;
  text-transform: uppercase;
  opacity: 0.62;
}

.login__pitch {
  position: relative;
  z-index: 1;
  max-width: 440px;
}
.login__pitch h1 {
  font-size: 34px;
  line-height: 1.28;
  font-weight: 650;
  letter-spacing: -0.02em;
  margin: 0 0 18px;
}
.login__pitch p {
  font-size: var(--text-md);
  line-height: 1.75;
  color: rgba(255, 255, 255, 0.76);
  margin: 0 0 26px;
}
.login__points {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 11px;
}
.login__points li {
  font-size: var(--text-sm);
  color: rgba(255, 255, 255, 0.72);
  padding-left: 20px;
  position: relative;
  line-height: 1.6;
}
.login__points li::before {
  content: '';
  position: absolute;
  left: 3px;
  top: 8px;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: rgba(150, 190, 255, 0.9);
}
.login__points b {
  color: var(--bg-surface);
  font-weight: 600;
}

.login__foot {
  position: relative;
  z-index: 1;
  font-size: var(--text-xs);
  letter-spacing: 0.06em;
  color: rgba(255, 255, 255, 0.42);
}

/* ------------------------------------------------------------------ 右侧 */
.login__main {
  display: grid;
  place-items: center;
  padding: 40px;
  background: var(--bg-surface);
}
.login__form {
  width: 100%;
  max-width: 344px;
}
.login__form-head {
  margin-bottom: 26px;
}
.login__form-head h2 {
  margin: 0 0 6px;
  font-size: 24px;
  font-weight: 650;
  color: var(--ink-900);
  letter-spacing: -0.02em;
}
.login__form-head p {
  margin: 0;
  font-size: var(--text-sm);
  color: var(--ink-500);
}
.login__error {
  margin-bottom: var(--space-3);
}
.login__submit {
  width: 100%;
  margin-top: var(--space-2);
  height: 42px;
  font-size: var(--text-base);
  letter-spacing: 0.01em;
}
.login__hint {
  margin: var(--space-5) 0 0;
  font-size: var(--text-xs);
  color: var(--ink-400);
  text-align: center;
  line-height: 1.6;
}

/* ------------------------------------------------------------------ 窄屏：去掉左侧 */
@media (max-width: 900px) {
  .login {
    grid-template-columns: 1fr;
  }
  .login__aside {
    display: none;
  }
  .login__main {
    padding: 24px;
  }
}
</style>
