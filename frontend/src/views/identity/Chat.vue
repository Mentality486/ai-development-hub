<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  getIdentity, selfTest, detectIntent, openChatStream, intentLabel, getSessionContext, resetChat,
  getChatHistory,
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
/** null = 还没测过。三态，不拿 false 当"没测过"，否则一进来就挂个红标。 */
const testResult = ref<SelfTestResult | null>(null)
const scrollEl = ref<HTMLElement | null>(null)
const previewIntent = ref<IntentName>('CHAT')
const sessionKey = 'web-chat'

const online = computed(() => testResult.value?.ok !== false)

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

/** silent=true 时不弹提示，用于挂载时先探一次。 */
async function onSelfTest(silent = false) {
  testing.value = true
  try {
    const r = await selfTest()
    testResult.value = r
    if (r.ok) {
      if (!silent) ElMessage.success(`连通正常（${r.usedModel}，${r.durationMs}ms）`)
    } else if (!silent) {
      ElMessage.error({ message: `模型不可用：${r.error}`, duration: 8000 })
    }
  } catch (e) {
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

/**
 * 把这段对话已经说过的话读回来。
 *
 * 上下文一直在后端存着，模型也一直在接着上文回 —— 缺的只是这一步回读。
 * 以前刷新一次界面就空了，用户会以为「没保存上下文」，其实是他看不到。
 *
 * 只在进来时读一次；之后每说一句都由 onSend 自己往数组里追加，
 * 不重读（重读会把正在流式的那个气泡覆盖掉）。
 */
async function loadHistory() {
  try {
    const r = await getChatHistory(sessionKey, 60)
    if (r.items.length === 0) return
    messages.value = r.items.map((m) => ({
      role: m.role,
      text: m.imageCount > 0 ? `${m.text}（附 ${m.imageCount} 张图片）` : m.text,
    }))
    // 读回来之后要停在最下面：用户关心的是"刚才说到哪"，不是最早那句
    scrollToBottom()
  } catch {
    // 读不到历史不该挡住对话：大不了这屏是空的，接着问照样能聊
  }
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
      testResult.value = { provider: '', model: '', ok: false, error: msg }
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
  // 历史先读：它是用户一进来最想看的东西（"我们刚才说到哪"）。
  // 这里必须串行排在最前，不能像以前那样放在最后 —— onSelfTest 是一次真实
  // 的模型调用，慢的时候要几秒，排在它后面的历史会被一直拖到那时才出现，
  // 表现就是"进去先看到空对话，过一会儿才刷出来"，像是没保存。
  await loadHistory()
  await loadIdentity()
  // 探模型放在后台：模型通不通不影响看历史，别让它挡住首屏
  void onSelfTest(true)
  void loadContext()
})
</script>

<template>
  <div class="page">
    <!-- 左：对话 -->
    <section class="talk">
      <header class="talk__head">
        <div class="who">
          <span class="who__mark">{{ identity?.name?.[0] ?? 'AI' }}</span>
          <div class="who__text">
            <div class="who__line">
              <b class="who__name">{{ identity?.name ?? '你的 AI' }}</b>
              <span class="who__pos">{{ identity?.position ?? 'AI 研发总监' }}</span>
            </div>
            <div class="who__model">
              <span class="dot" :class="online ? 'dot--ok' : 'dot--bad'" />
              {{ online ? (identity?.llmModel ?? '未配置模型') : '模型不通' }}
            </div>
          </div>
        </div>
        <div class="talk__acts">
          <el-button size="small" :loading="testing" @click="onSelfTest(false)">测试模型</el-button>
          <el-button size="small" text @click="onReset">重新开始</el-button>
        </div>
      </header>

      <div ref="scrollEl" class="msgs">
        <!-- 空态给三个可直接点的开局，比一段说明文字有用 -->
        <div v-if="messages.length === 0" class="blank">
          <div class="blank__mark">{{ identity?.name?.[0] ?? 'AI' }}</div>
          <div class="blank__title">跟 {{ identity?.name ?? '你的 AI' }} 说点什么</div>
          <div class="blank__hint">
            他能理解需求、拆解、派活给 Claude Code / Codex / OpenCode，做完给你汇报结果。
          </div>
          <div class="blank__ideas">
            <button
              v-for="idea in [
                '看一下 mgiot-pms 里最近改过的接口，有没有漏掉的空指针',
                '把 ai-development-hub 的单元测试跑一遍，失败的列出来',
                '今天有哪些任务还没跑完，分别卡在哪一步',
              ]"
              :key="idea"
              class="idea"
              @click="draft = idea; scheduleIntentPreview()"
            >
              {{ idea }}
            </button>
          </div>
        </div>

        <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
          <span class="msg__avatar">{{ m.role === 'user' ? '我' : (identity?.name?.[0] ?? '明') }}</span>
          <div class="msg__body">
            <div v-if="m.intent" class="msg__intent">
              <span class="intent" :class="'intent--' + m.intent.toLowerCase()">
                {{ intentLabel(m.intent).text }}
              </span>
              <span v-if="m.intentReason" class="msg__reason">{{ m.intentReason }}</span>
            </div>
            <div class="bubble" v-text="m.text || (m.streaming ? '' : '')" />
            <span v-if="m.streaming && !m.text" class="typing"><i /><i /><i /></span>
          </div>
        </div>
      </div>

      <footer class="composer">
        <el-input
          v-model="draft"
          type="textarea"
          :rows="3"
          resize="none"
          placeholder="说说你要做什么…（Ctrl+Enter 发送）"
          @input="scheduleIntentPreview"
          @keydown.ctrl.enter.prevent="onSend"
        />
        <div class="composer__foot">
          <span class="composer__hint">
            <template v-if="draft.trim()">
              将判定为 <b>{{ intentLabel(previewIntent).text }}</b>
            </template>
            <template v-else>Ctrl + Enter 发送</template>
          </span>
          <el-button type="primary" :loading="sending" :disabled="!draft.trim()" @click="onSend">
            发送
          </el-button>
        </div>
      </footer>
    </section>

    <!-- 右：状态摘要（配置都去 /identity 改，这里只读） -->
    <aside class="side">
      <section class="panel">
        <header class="panel__head">
          <h2 class="panel__title">我现在的状态</h2>
          <button class="link" @click="router.push('/identity')">去改</button>
        </header>
        <dl class="facts">
          <div class="facts__row">
            <dt>名字</dt>
            <dd>{{ identity?.name ?? '—' }}</dd>
          </div>
          <div class="facts__row">
            <dt>职位</dt>
            <dd>{{ identity?.position ?? '—' }}</dd>
          </div>
          <div class="facts__row">
            <dt>接入点</dt>
            <dd class="mono">{{ identity?.llmProvider ?? '—' }}</dd>
          </div>
          <div class="facts__row">
            <dt>模型</dt>
            <dd class="mono">{{ identity?.llmModel ?? '未配置' }}</dd>
          </div>
        </dl>

        <!--
          上下文占用。
          比例分母是模型的 context_window，没登记过的模型分母为 null —— 这时候
          只显示已用 token，不画进度条。给一个"用了 37%"的假进度条，
          比不画更让人误判"还很宽裕"。
        -->
        <div class="ctx">
          <div class="ctx__head">
            <span class="ctx__label">本次对话上下文</span>
            <span class="ctx__num">
              <template v-if="ctx?.known">{{ (ctx.promptTokens ?? 0).toLocaleString() }}</template>
              <template v-else>—</template>
            </span>
          </div>
          <div v-if="ctx?.known && ctx.ratio != null" class="ctx__track">
            <span
              class="ctx__fill"
              :class="{ 'ctx__fill--warn': ctx.ratio >= 80 }"
              :style="{ width: Math.min(ctx.ratio, 100) + '%' }"
            />
          </div>
          <div class="ctx__foot">
            <template v-if="ctx?.known && ctx.contextWindow">
              上限 {{ ctx.contextWindow.toLocaleString() }} tokens · 已用 {{ ctx.ratio }}%
            </template>
            <template v-else-if="ctx?.known">这个模型没登记上下文窗口，只能看已用量</template>
            <template v-else>还没调用过，或这个模型不返回用量</template>
          </div>
        </div>

        <div v-if="testResult && !testResult.ok" class="fail">
          <b>模型不通</b>
          <p>{{ testResult.error }}</p>
        </div>
      </section>

      <section class="panel">
        <header class="panel__head">
          <h2 class="panel__title">我的人格</h2>
          <span v-if="!personaReady" class="warn-pill">有文件缺失</span>
        </header>
        <div class="persona">
          <div v-for="k in fileKeys" :key="k" class="persona__row">
            <span class="persona__name">{{ fileLabel(k) }}</span>
            <span v-if="!identity?.files?.[k]?.exists" class="persona__miss">文件不存在</span>
            <span v-else class="persona__ok">
              已加载 {{ (identity?.files?.[k]?.content ?? '').length }} 字
            </span>
          </div>
        </div>
        <button class="ghost" @click="router.push('/identity')">编辑人格</button>
        <p class="panel__note">改完立即生效，下一句话就用新的。</p>
      </section>
    </aside>
  </div>
</template>

<style scoped>
.page {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 336px;
  gap: var(--space-3);
  align-items: stretch;
  height: calc(100vh - var(--header-height) - var(--space-5) * 2);
  min-height: 460px;
}

/* ------------------------------------------------------------------ 对话区 */
.talk {
  display: flex;
  flex-direction: column;
  min-width: 0;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  overflow: hidden;
}

.talk__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding: var(--space-3) var(--space-4);
  border-bottom: 1px solid var(--border);
  flex: none;
}
.who {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.who__mark {
  width: 32px;
  height: 32px;
  flex: none;
  border-radius: 9px;
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
  color: var(--bg-surface);
  font-size: var(--text-sm);
  font-weight: 650;
  display: grid;
  place-items: center;
}
.who__line {
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.who__name {
  font-size: var(--text-base);
  color: var(--ink-900);
}
.who__pos {
  font-size: var(--text-xs);
  color: var(--ink-400);
}
.who__model {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  color: var(--ink-500);
  margin-top: 1px;
}
.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex: none;
}
.dot--ok {
  background: var(--success);
}
.dot--bad {
  background: var(--danger);
}
.talk__acts {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex: none;
}

.msgs {
  flex: 1;
  overflow-y: auto;
  padding: var(--space-4);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  background: var(--bg-subtle);
}

/* 空态 */
.blank {
  margin: auto;
  text-align: center;
  max-width: 460px;
  padding: var(--space-6) var(--space-4);
}
.blank__mark {
  width: 44px;
  height: 44px;
  margin: 0 auto var(--space-3);
  border-radius: 12px;
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
  color: var(--bg-surface);
  font-size: var(--text-lg);
  font-weight: 650;
  display: grid;
  place-items: center;
}
.blank__title {
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-800);
  margin-bottom: 6px;
}
.blank__hint {
  font-size: var(--text-xs);
  color: var(--ink-500);
  line-height: 1.8;
}
.blank__ideas {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: var(--space-4);
}
.idea {
  text-align: left;
  padding: 9px var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  font-size: var(--text-xs);
  color: var(--ink-600);
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s;
}
.idea:hover {
  border-color: var(--brand-200);
  color: var(--brand-600);
}

/* 消息 */
.msg {
  display: flex;
  gap: 9px;
  align-items: flex-start;
}
.msg.user {
  flex-direction: row-reverse;
}
.msg__avatar {
  width: 26px;
  height: 26px;
  flex: none;
  border-radius: 50%;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--ink-500);
  font-size: 11px;
  font-weight: 600;
  display: grid;
  place-items: center;
}
.msg.user .msg__avatar {
  background: var(--ink-100);
  border-color: transparent;
  color: var(--ink-600);
}
.msg__body {
  max-width: min(76%, 720px);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.msg.user .msg__body {
  align-items: flex-end;
}
.msg__intent {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.intent {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-600);
  letter-spacing: 0.02em;
}
.intent--create_task {
  background: var(--brand-50);
  color: var(--brand-700);
}
.intent--query {
  background: var(--success-bg);
  color: var(--success-dark);
}
.msg__reason {
  font-size: 11px;
  color: var(--ink-400);
}
.bubble {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: 9px var(--space-3);
  font-size: var(--text-base);
  line-height: 1.78;
  color: var(--ink-800);
  white-space: pre-wrap;
  word-break: break-word;
}
.msg.user .bubble {
  background: var(--brand-500);
  border-color: var(--brand-500);
  color: var(--bg-surface);
}

/* 三个跳动的点，表示还在生成 */
.typing {
  display: inline-flex;
  gap: 3px;
  padding: 4px 2px;
}
.typing i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--ink-300);
  animation: blink 1.2s infinite;
}
.typing i:nth-child(2) {
  animation-delay: 0.18s;
}
.typing i:nth-child(3) {
  animation-delay: 0.36s;
}
@keyframes blink {
  0%, 60%, 100% { opacity: 0.35; }
  30% { opacity: 1; }
}

/* 输入区 */
.composer {
  flex: none;
  padding: var(--space-3) var(--space-4) var(--space-3);
  border-top: 1px solid var(--border);
  background: var(--bg-surface);
}
.composer__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: var(--space-2);
}
.composer__hint {
  font-size: 11px;
  color: var(--ink-400);
}
.composer__hint b {
  color: var(--brand-600);
  font-weight: 600;
}

/* ------------------------------------------------------------------ 右栏 */
.side {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  min-height: 0;
  overflow-y: auto;
}

.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
}
.panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.panel__title {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__note {
  margin: var(--space-2) 0 0;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.7;
}

.link {
  border: none;
  background: none;
  padding: 0;
  font-size: var(--text-xs);
  color: var(--brand-600);
  cursor: pointer;
}
.link:hover {
  color: var(--brand-700);
  text-decoration: underline;
}

.facts {
  margin: 0;
  display: flex;
  flex-direction: column;
}
.facts__row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
  padding: 5px 0;
  font-size: var(--text-xs);
}
.facts__row + .facts__row {
  border-top: 1px dashed var(--border);
}
.facts dt {
  color: var(--ink-400);
  flex: none;
}
.facts dd {
  margin: 0;
  color: var(--ink-800);
  text-align: right;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.mono {
  font-family: var(--font-mono);
  font-size: 11px;
}

/* 上下文条 */
.ctx {
  margin-top: var(--space-3);
  padding-top: var(--space-3);
  border-top: 1px dashed var(--border);
}
.ctx__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: 6px;
}
.ctx__label {
  font-size: var(--text-xs);
  color: var(--ink-500);
}
.ctx__num {
  font-size: var(--text-xs);
  font-family: var(--font-mono);
  color: var(--ink-800);
  font-variant-numeric: tabular-nums;
}
.ctx__track {
  height: 5px;
  border-radius: var(--radius-full);
  background: var(--ink-100);
  overflow: hidden;
}
.ctx__fill {
  display: block;
  height: 100%;
  border-radius: var(--radius-full);
  background: var(--brand-500);
  transition: width 0.25s;
}
.ctx__fill--warn {
  background: var(--warning);
}
.ctx__foot {
  margin-top: 6px;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.6;
}

/* 模型不通 */
.fail {
  margin-top: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
}
.fail b {
  font-size: var(--text-xs);
  color: var(--danger-dark);
}
.fail p {
  margin: 3px 0 0;
  font-size: 11px;
  line-height: 1.65;
  color: var(--ink-600);
  word-break: break-word;
}

/* 人格 */
.persona {
  display: flex;
  flex-direction: column;
}
.persona__row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 0;
  font-size: var(--text-xs);
}
.persona__row + .persona__row {
  border-top: 1px dashed var(--border);
}
.persona__name {
  color: var(--ink-500);
}
.persona__ok {
  color: var(--success-dark);
  font-size: 11px;
}
.persona__miss {
  color: var(--warning-dark);
  font-size: 11px;
}
.warn-pill {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.ghost {
  width: 100%;
  margin-top: var(--space-3);
  padding: 7px 0;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  font-size: var(--text-xs);
  color: var(--ink-600);
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s;
}
.ghost:hover {
  border-color: var(--brand-200);
  color: var(--brand-600);
}

@media (max-width: 1180px) {
  .page {
    grid-template-columns: minmax(0, 1fr);
    height: auto;
  }
  .talk {
    height: 68vh;
    min-height: 420px;
  }
  .side {
    overflow: visible;
  }
}
</style>
