<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  getIdentity, selfTest, detectIntent, openChatStream, intentLabel, getSessionContext, resetChat,
  type IdentityView, type IntentName, type SelfTestResult, type SessionContext
} from '@/api/identity'

interface ChatMsg {
  role: 'user' | 'assistant'
  text: string
  streaming?: boolean
  intent?: IntentName
  intentReason?: string
}

const router = useRouter()

const identity = ref<IdentityView | null>(null)
const messages = ref<ChatMsg[]>([])
const draft = ref('')
const sending = ref(false)
const testing = ref(false)
const testResult = ref<SelfTestResult | null>(null)
const online = ref(true)
const scrollEl = ref<HTMLElement | null>(null)
const previewIntent = ref<IntentName>('CHAT')
const sessionKey = 'web-chat'

/**
 * 这段对话当前占了多少上下文。
 *
 * 数字来自后端用量表里"这个会话最近一次调用的 promptTokens" ——
 * 也就是说它是上游实际算出来的，不是前端数字数。前端自己数永远对不上：
 * 中文一个字可能 1~2 token，代码又是别的比例，还有系统提示词那一大段。
 */
const ctx = ref<SessionContext | null>(null)

async function loadContext() {
  try {
    ctx.value = await getSessionContext(sessionKey)
  } catch {
    // 用量是观察项，取不到就显示"—"，不能因此打断对话
  }
}

const fileKeys = ['profile', 'personality', 'rules'] as const
function fileLabel(k: string) {
  return { profile: '职责', personality: '性格', rules: '规则' }[k] ?? k
}

/** 人格是否齐全。缺文件时给出提示，而不是让人以为"我没人格"。 */
const personaReady = computed(
  () => fileKeys.every((k) => identity.value?.files?.[k]?.exists)
)

/** 输入变化时实时判定意图，让用户在点发送前就知道这句话会被当成什么。 */
let intentTimer: number | undefined
function scheduleIntentPreview() {
  window.clearTimeout(intentTimer)
  intentTimer = window.setTimeout(async () => {
    const t = draft.value.trim()
    if (t.length < 2) return
    try {
      const r = await detectIntent(t)
      previewIntent.value = r.intent
    } catch {
      // 预览失败不影响发送
    }
  }, 350)
}

async function loadIdentity() {
  try {
    const data = await getIdentity()
    identity.value = data
    if (!data.initialized) ElMessage.warning('AI 身份尚未初始化')
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/** silent=true 时不弹成功提示，用于挂载时先探一次。 */
async function onSelfTest(silent = false) {
  testing.value = true
  try {
    const r = await selfTest()
    testResult.value = r
    online.value = r.ok
    if (r.ok) {
      if (!silent) ElMessage.success(`连通正常（${r.usedModel}，${r.durationMs}ms）`)
    } else if (!silent) {
      ElMessage.error({ message: `模型不可用：${r.error}`, duration: 8000 })
    }
  } catch (e) {
    online.value = false
    testResult.value = { provider: '', model: '', ok: false, error: (e as Error).message }
    if (!silent) ElMessage.error((e as Error).message)
  } finally {
    testing.value = false
  }
}

function scrollToBottom() {
  nextTick(() => {
    if (scrollEl.value) scrollEl.value.scrollTop = scrollEl.value.scrollHeight
  })
}

async function onSend() {
  const text = draft.value.trim()
  if (!text || sending.value) return

  let intent: IntentName = 'CHAT'
  let reason = ''
  try {
    const r = await detectIntent(text)
    intent = r.intent
    reason = r.reason
  } catch {
    // 判不出就按聊天处理
  }

  messages.value.push({ role: 'user', text, intent, intentReason: reason })
  const reply: ChatMsg = { role: 'assistant', text: '', streaming: true }
  messages.value.push(reply)
  draft.value = ''
  sending.value = true
  scrollToBottom()

  const token = localStorage.getItem('aihub_token') ?? ''
  openChatStream(
    text,
    sessionKey,
    token,
    (delta) => {
      reply.text += delta
      online.value = true
      scrollToBottom()
    },
    () => {
      reply.streaming = false
      sending.value = false
      scrollToBottom()
      // 回答结束后刷新上下文占用：这一轮的 token 已经落库，现在读到的是最新值
      void loadContext()
    },
    (msg) => {
      reply.streaming = false
      reply.text = reply.text || `出错了：${msg}`
      sending.value = false
      online.value = false
      ElMessage.error(msg)
    }
  )
}

/**
 * 重新开始。
 *
 * 以前这里只做了 `messages.value = []` —— 清了界面，后端历史一个字没动。
 * 用户以为自己从头开始了，接着问"我们刚才说到哪"，小明照样答得出来，
 * 于是会怀疑这个按钮是不是假的。现在必须先让后端把这段对话关掉，
 * 成功之后再清界面；后端失败就保留界面，至少不会让用户误以为重置成功。
 */
async function onReset() {
  try {
    await resetChat(sessionKey)
    messages.value = []
    ElMessage.success('已重新开始')
    // 新对话的上下文占用是 0，刷新一下右栏
    void loadContext()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

onMounted(async () => {
  await loadIdentity()
  // 进来就探一次，省得用户先打字才发现模型不通
  await onSelfTest(true)
  await loadContext()
})
</script>

<template>
  <div class="chat-page">
    <!-- 左栏：跟小明对话 -->
    <el-card class="chat-card" shadow="never">
      <template #header>
        <div class="chat-head">
          <div class="who">
            <el-avatar :size="34" class="avatar">{{ identity?.name?.[0] ?? '明' }}</el-avatar>
            <div>
              <div class="name-line">
                <b>{{ identity?.name ?? '小明' }}</b>
                <span class="pos">{{ identity?.position ?? 'AI 研发总监' }}</span>
              </div>
              <div class="model-line">
                当前模型 {{ identity?.llmModel ?? '未配置' }}
                <el-tag v-if="!online" type="danger" size="small">未连通</el-tag>
              </div>
            </div>
          </div>
          <div class="head-actions">
            <el-button text size="small" :loading="testing" @click="onSelfTest(false)">测试模型</el-button>
            <el-button text size="small" @click="onReset">重新开始</el-button>
          </div>
        </div>
      </template>

      <div ref="scrollEl" class="messages">
        <div v-if="messages.length === 0" class="empty">
          <div class="empty-title">跟小明说点什么</div>
          <div class="empty-hint">
            他能理解需求、派活给 Claude Code / Codex / OpenCode，做完给你汇报。<br />
            试试：「帮我在这三个文件里找一下空指针风险」
          </div>
        </div>
        <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
          <el-avatar :size="28" class="msg-avatar">
            {{ m.role === 'user' ? '我' : (identity?.name?.[0] ?? '明') }}
          </el-avatar>
          <div class="bubble">
            <div v-if="m.intent" class="intent-line">
              <el-tag :type="intentLabel(m.intent).type" size="small" effect="plain">
                {{ intentLabel(m.intent).text }}
              </el-tag>
              <span class="intent-reason">{{ m.intentReason }}</span>
            </div>
            <div class="text" v-text="m.text || (m.streaming ? '…' : '')"></div>
          </div>
        </div>
      </div>

      <div class="composer">
        <el-input
          v-model="draft"
          type="textarea"
          :rows="3"
          resize="none"
          placeholder="说说你要做什么…（Ctrl+Enter 发送）"
          @input="scheduleIntentPreview"
          @keydown.ctrl.enter.prevent="onSend"
        />
        <div class="composer-right">
          <div class="hint">
            {{ draft.trim() ? `将判定为「${intentLabel(previewIntent).text}」` : '' }}
          </div>
          <el-button type="primary" :loading="sending" :disabled="!draft.trim()" @click="onSend">
            发送
          </el-button>
        </div>
      </div>
    </el-card>

    <!-- 右栏：身份摘要 -->
    <!--
      这里只放"我现在是谁、用什么模型"，改配置去 /identity 页。
      原先整块身份管理与人格编辑器都塞在这里，导致同一份内容在两个页面各有一份，
      改了一处另一处没改就会打架。
    -->
    <div class="side">
      <el-card shadow="never">
        <template #header>
          <div class="card-hd">
            <b>我现在的状态</b>
            <el-button link type="primary" size="small" @click="router.push('/identity')">
              去改
            </el-button>
          </div>
        </template>
        <el-descriptions :column="1" size="small" border>
          <el-descriptions-item label="名字">{{ identity?.name ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="职位">{{ identity?.position ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="接入点">{{ identity?.llmProvider ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="模型">
            {{ identity?.llmModel ?? '未配置' }}
            <el-tag v-if="!online" type="danger" size="small" style="margin-left: 6px">未连通</el-tag>
          </el-descriptions-item>
        </el-descriptions>
        <div class="test-row">
          <el-button size="small" :loading="testing" @click="onSelfTest(false)">测一下通不通</el-button>
        </div>

        <!--
          上下文占用。
          比例分母是模型的 context_window，没登记过的模型分母为 null —— 这时候
          只显示已用 token，不画进度条。给一个"用了 37%"的假进度条，
          比不画更让人误判"还很宽裕"。
        -->
        <div class="ctx-block">
          <div class="ctx-hd">
            <span class="ctx-label">本次对话上下文</span>
            <span class="ctx-num">
              <template v-if="ctx?.known">
                {{ (ctx.promptTokens ?? 0).toLocaleString() }} tokens
              </template>
              <template v-else>—</template>
            </span>
          </div>
          <el-progress
            v-if="ctx?.known && ctx.ratio != null"
            :percentage="Math.min(ctx.ratio, 100)"
            :stroke-width="8"
            :status="ctx.ratio >= 80 ? 'warning' : undefined"
            :format="() => `${ctx?.ratio}%`"
          />
          <div v-if="ctx?.known && ctx.contextWindow" class="ctx-sub">
            上限 {{ ctx.contextWindow.toLocaleString() }} · 模型 {{ ctx.model }}
          </div>
          <div v-else-if="ctx?.known" class="ctx-sub">这个模型没登记上下文窗口，只能看已用量</div>
          <div v-else class="ctx-sub">还没调用过，或这个模型不返回用量</div>
        </div>

        <el-alert
          v-if="testResult && !testResult.ok"
          type="error"
          :closable="false"
          show-icon
          style="margin-top: 10px"
          title="模型不通"
          :description="testResult.error"
        />
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-hd">
            <b>我的人格</b>
            <el-tag v-if="!personaReady" type="warning" size="small">有文件缺失</el-tag>
          </div>
        </template>
        <div class="persona-list">
          <div v-for="k in fileKeys" :key="k" class="persona-row">
            <span class="persona-name">{{ fileLabel(k) }}</span>
            <el-tag v-if="!identity?.files?.[k]?.exists" type="warning" size="small">文件不存在</el-tag>
            <span v-else class="persona-ok">
              已加载 {{ (identity?.files?.[k]?.content ?? '').length }} 字
            </span>
          </div>
        </div>
        <el-button size="small" style="margin-top: 10px" @click="router.push('/identity')">
          编辑人格
        </el-button>
        <div class="tip">改完立即生效，下一句话就用新的。</div>
      </el-card>
    </div>
  </div>
</template>

<style scoped>
.chat-page { display: grid; grid-template-columns: 1fr 380px; gap: 16px; align-items: start; }
.chat-card { display: flex; flex-direction: column; height: calc(100vh - 130px); }
.chat-head { display: flex; align-items: center; justify-content: space-between; }
.who { display: flex; align-items: center; gap: 10px; }
.avatar { background: var(--brand-500); font-size: 15px; }
.name-line { display: flex; align-items: baseline; gap: 8px; }
.pos { color: var(--ink-500); font-size: 12px; }
.model-line { color: var(--ink-400); font-size: 12px; display: flex; align-items: center; gap: 6px; }
.head-actions { display: flex; gap: 4px; }

.messages { flex: 1; overflow-y: auto; padding: 4px 4px 12px; }
.empty { text-align: center; padding: 80px 20px; }
.empty-title { font-size: 16px; color: var(--ink-600); margin-bottom: 10px; }
.empty-hint { color: var(--ink-500); font-size: 13px; line-height: 1.9; }

.msg { display: flex; gap: 10px; margin-bottom: 16px; }
.msg.user { flex-direction: row-reverse; }
.msg-avatar { flex: 0 0 28px; background: var(--ink-100); color: var(--ink-600); font-size: 12px; }
.msg.user .msg-avatar { background: var(--brand-500); color: var(--bg-surface); }
.bubble { max-width: 76%; background: var(--bg-subtle); border-radius: 8px; padding: 10px 12px; }
.msg.user .bubble { background: var(--brand-50); }
.intent-line { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.intent-reason { color: var(--ink-400); font-size: 11px; }
.text { white-space: pre-wrap; word-break: break-word; font-size: 14px; line-height: 1.75; color: var(--ink-900); }

.composer { border-top: 1px solid var(--ink-100); padding-top: 12px; }
.composer-right { display: flex; align-items: center; justify-content: space-between; margin-top: 8px; }
.hint { color: var(--ink-400); font-size: 12px; }

.side { display: flex; flex-direction: column; gap: 16px; }
.card-hd { display: flex; align-items: baseline; gap: 8px; justify-content: space-between; }
.tip { color: var(--ink-400); font-size: 12px; margin-top: 8px; line-height: 1.7; }
.test-row { display: flex; align-items: center; gap: 10px; margin-top: 10px; }
.ctx-block { margin-top: 14px; padding-top: 12px; border-top: 1px dashed var(--border); }
.ctx-hd { display: flex; align-items: baseline; justify-content: space-between; margin-bottom: 6px; }
.ctx-label { color: var(--ink-600); font-size: 13px; }
.ctx-num { color: var(--ink-900); font-size: 13px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.ctx-sub { color: var(--ink-400); font-size: 11px; margin-top: 6px; line-height: 1.6; }
.persona-list { display: flex; flex-direction: column; gap: 8px; }
.persona-row { display: flex; align-items: center; justify-content: space-between; font-size: 13px; }
.persona-name { color: var(--ink-600); }
.persona-ok { color: var(--success); font-size: 12px; }
</style>
