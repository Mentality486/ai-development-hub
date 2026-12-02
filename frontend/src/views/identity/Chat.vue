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
            <el-button text size="small" :loading="testing" @click="onSelfTest">测试模型</el-button>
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
          <el-avatar :size="28" class="msg-avatar">{{ m.role === 'user' ? '我' : (identity?.name?.[0] ?? '明') }}</el-avatar>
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

    <!-- 右栏：身份与模型 -->
    <div class="side">
      <el-card shadow="never">
        <template #header>
          <div class="card-hd">
            <b>我的大模型</b>
            <el-button link type="primary" size="small" @click="providerDlg = true">
              管理接入点
            </el-button>
          </div>
        </template>

        <!-- 供应商：先选连哪家，再选这家的哪个模型。两件事分开做，
             否则"我只想换 v4-pro，结果被顺带切到了另一个供应商"。 -->
        <div class="field">
          <span class="field-lb">接入点</span>
          <el-select
            :model-value="identity?.llmProvider ?? ''"
            style="width: 100%"
            :loading="switching"
            @change="onSwitchProvider"
          >
            <el-option
              v-for="p in providers"
              :key="p.provider"
              :value="p.provider"
              :label="p.displayName"
              :disabled="!p.keyPresent || p.modelCount === 0"
            >
              <div class="opt">
                <span>{{ p.displayName }}</span>
                <span class="opt-note">
                  <template v-if="!p.keyPresent">缺密钥</template>
                  <template v-else-if="p.modelCount === 0">无模型</template>
                  <template v-else>{{ p.modelCount }} 个模型</template>
                </span>
              </div>
            </el-option>
          </el-select>
        </div>

        <div class="field">
          <span class="field-lb">模型</span>
          <el-select
            :model-value="identity?.llmModel ?? ''"
            style="width: 100%"
            :loading="switching"
            @change="onSwitchModel"
          >
            <el-option
              v-for="m in modelList"
              :key="m.modelId"
              :value="m.modelId"
              :label="`${m.displayName}`"
            >
              <div class="opt">
                <span>{{ m.displayName }}</span>
                <span class="opt-note">{{ m.note ?? '' }}</span>
              </div>
            </el-option>
          </el-select>
        </div>

        <div class="tip">
          换完立刻生效，下一句话就用新模型。密钥只从 deploy/.env 读，页面不碰。
        </div>
        <div class="test-row">
          <el-button size="small" :loading="testing" @click="onSelfTest">测一下通不通</el-button>
          <span v-if="testResult" class="test-rst" :class="{ bad: !testResult.ok }">
            <template v-if="testResult.ok">
              通了 · {{ testResult.usedModel }} · {{ testResult.durationMs }}ms
            </template>
            <template v-else>{{ testResult.error }}</template>
          </span>
        </div>
      </el-card>

      <!-- 接入点管理 -->
      <el-dialog v-model="providerDlg" title="大模型接入点" width="720px">
        <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px">
          任何 OpenAI 兼容的接口都能接。密钥不在这里填 —— 只填"密钥放在哪个环境变量里"，
          真值写在 deploy/.env，重启后端生效。
        </el-alert>

        <el-table :data="providers" size="small">
          <el-table-column prop="displayName" label="名称" width="120" />
          <el-table-column prop="baseUrl" label="接口地址" min-width="220" show-overflow-tooltip />
          <el-table-column prop="apiKeyEnv" label="密钥变量" width="160" />
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.current" type="success" size="small">在用</el-tag>
              <el-tag v-else-if="!row.keyPresent" type="danger" size="small">缺密钥</el-tag>
              <el-tag v-else type="info" size="small">可用</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="110">
            <template #default="{ row }">
              <el-button
                link
                type="danger"
                size="small"
                :disabled="row.current"
                @click="onDeleteProvider(row)"
              >
                删除
              </el-button>
            </template>
          </el-table-column>
        </el-table>

        <el-divider content-position="left">新增一个</el-divider>
        <el-form :model="pForm" label-width="96px" size="small">
          <el-form-item label="标识">
            <el-input v-model="pForm.provider" placeholder="小写字母数字，如 myrelay" />
          </el-form-item>
          <el-form-item label="显示名">
            <el-input v-model="pForm.displayName" placeholder="如 WorkBuddy 中转" />
          </el-form-item>
          <el-form-item label="接口地址">
            <el-input v-model="pForm.baseUrl" placeholder="https://xxx/v1（不要带 /chat/completions）" />
          </el-form-item>
          <el-form-item label="密钥变量名">
            <el-input v-model="pForm.apiKeyEnv" placeholder="如 MYRELAY_API_KEY" />
          </el-form-item>
          <el-form-item label="模型前缀">
            <el-input v-model="pForm.modelPrefix" placeholder="留空即可，多数不需要" />
          </el-form-item>
        </el-form>
        <div class="dlg-tip">
          新增后要在 deploy/.env 里加一行 <code>密钥变量名=真实密钥</code>，
          然后 <code>bash deploy/stop.sh &amp;&amp; bash deploy/start.sh backend</code> 才能用。
        </div>

        <template #footer>
          <el-button @click="providerDlg = false">关闭</el-button>
          <el-button type="primary" :loading="savingProvider" @click="onSaveProvider">保存</el-button>
        </template>
      </el-dialog>

      <el-card shadow="never">
        <template #header>
          <div class="card-hd">
            <b>我的人格</b>
            <span class="tiny">来自 Markdown 文件，改完即生效</span>
          </div>
        </template>
        <el-tabs v-model="activeFile">
          <el-tab-pane v-for="k in fileKeys" :key="k" :label="fileLabel(k)" :name="k">
            <div class="file-meta">
              <code>{{ identity?.files?.[k]?.path ?? '' }}</code>
              <el-tag v-if="!identity?.files?.[k]?.exists" type="warning" size="small">文件不存在</el-tag>
            </div>
            <el-input v-model="fileDraft[k]" type="textarea" :rows="14" resize="vertical" />
            <div class="file-actions">
              <el-button size="small" :loading="saving === k" @click="onSaveFile(k)">保存</el-button>
            </div>
          </el-tab-pane>
        </el-tabs>
      </el-card>

      <el-card shadow="never">
        <template #header><b>实际下发的 system prompt</b></template>
        <el-input :model-value="identity?.systemPrompt ?? ''" type="textarea" :rows="8" readonly />
        <div class="tip">
          你和我说的话，都会带这段前缀。人格文件改了，这里立刻变。
        </div>
      </el-card>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getIdentity, listIdentityModels, switchIdentityModel, selfTest, saveIdentityFile,
  detectIntent, openChatStream, intentLabel,
  listProviders, switchProvider, saveProvider, deleteProvider,
  type IdentityView, type ModelItem, type IntentName, type ProviderItem, type SelfTestResult
} from '@/api/identity'

interface ChatMsg {
  role: 'user' | 'assistant'
  text: string
  streaming?: boolean
  intent?: IntentName
  intentReason?: string
}

const identity = ref<IdentityView | null>(null)
const modelList = ref<ModelItem[]>([])
const providers = ref<ProviderItem[]>([])
const providerDlg = ref(false)
const savingProvider = ref(false)
const pForm = reactive({
  provider: '',
  displayName: '',
  baseUrl: '',
  apiKeyEnv: '',
  modelPrefix: ''
})
const messages = ref<ChatMsg[]>([])
const draft = ref('')
const sending = ref(false)
const switching = ref(false)
const testing = ref(false)
const testResult = ref<SelfTestResult | null>(null)
const saving = ref<string | null>(null)
const online = ref(true)
const scrollEl = ref<HTMLElement | null>(null)
const activeFile = ref('profile')
const fileDraft = reactive<Record<string, string>>({})
const previewIntent = ref<IntentName>('CHAT')
const sessionKey = 'web-chat'

const fileKeys = ['profile', 'personality', 'rules'] as const
function fileLabel(k: string) {
  return { profile: '职责', personality: '性格', rules: '规则' }[k] ?? k
}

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
  const data = await getIdentity()
  identity.value = data
  if (!data.initialized) {
    ElMessage.warning('AI 身份尚未初始化')
    return
  }
  for (const k of fileKeys) {
    fileDraft[k] = data.files?.[k]?.content ?? ''
  }
}

async function loadModels() {
  const m = await listIdentityModels()
  modelList.value = m.items
}

async function loadProviders() {
  try {
    const p = await listProviders()
    providers.value = p.items
  } catch {
    // 供应商清单拿不到时静默降级：模型下拉仍可用，不阻塞对话
    providers.value = []
  }
}

/** 切接入点。后端会连带把模型落到这家的第一个，所以这里要把模型清单也重载。 */
async function onSwitchProvider(v: string) {
  if (!v || v === identity.value?.llmProvider) return
  switching.value = true
  try {
    const r = await switchProvider(v)
    if (identity.value) {
      identity.value.llmProvider = r.llmProvider
      identity.value.llmModel = r.llmModel
    }
    ElMessage.success(`已切到 ${v}，模型 ${r.llmModel}`)
    await Promise.all([loadModels(), loadProviders(), loadIdentity()])
    await onSelfTest(true)
  } catch (e) {
    ElMessage.error({ message: (e as Error).message, duration: 8000 })
    // 失败要把下拉框的显示回滚到真实状态，否则界面会停在用户选的那个值上骗人
    await Promise.all([loadProviders(), loadIdentity()])
  } finally {
    switching.value = false
  }
}

async function onSaveProvider() {
  if (!pForm.provider.trim() || !pForm.displayName.trim()
      || !pForm.baseUrl.trim() || !pForm.apiKeyEnv.trim()) {
    ElMessage.warning('四项必填：标识、显示名、接口地址、密钥变量名')
    return
  }
  savingProvider.value = true
  try {
    await saveProvider({
      provider: pForm.provider.trim(),
      displayName: pForm.displayName.trim(),
      baseUrl: pForm.baseUrl.trim(),
      apiKeyEnv: pForm.apiKeyEnv.trim(),
      modelPrefix: pForm.modelPrefix.trim() || null
    })
    ElMessage.success(`已保存 ${pForm.provider}，记得去 deploy/.env 加密钥再重启`)
    pForm.provider = ''
    pForm.displayName = ''
    pForm.baseUrl = ''
    pForm.apiKeyEnv = ''
    pForm.modelPrefix = ''
    await loadProviders()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingProvider.value = false
  }
}

async function onDeleteProvider(row: ProviderItem) {
  try {
    await ElMessageBox.confirm(
      `删除接入点「${row.displayName}」会同时删掉它下面的 ${row.modelCount} 个模型。确定？`,
      '删除接入点',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteProvider(row.provider)
    ElMessage.success('已删除')
    await Promise.all([loadProviders(), loadModels()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onSwitchModel(v: string) {
  switching.value = true
  try {
    const r = await switchIdentityModel(v)
    if (identity.value) identity.value.llmModel = r.llmModel
    ElMessage.success(`已切到 ${r.llmModel}`)
    await onSelfTest(true)
  } catch (e) {
    ElMessage.error((e as Error).message)
    await loadIdentity()
  } finally {
    switching.value = false
  }
}

/** silent=true 时不弹成功提示，用于切模型后自动顺带验证。 */
async function onSelfTest(silent = false) {
  testing.value = true
  try {
    const r = await selfTest()
    testResult.value = r
    online.value = r.ok
    if (r.ok) {
      if (!silent) ElMessage.success(`连通正常（${r.usedModel}，${r.durationMs}ms）`)
      else ElMessage.success(`新模型可用（${r.usedModel}，${r.durationMs}ms）`)
    } else {
      ElMessage.error({ message: `模型不可用：${r.error}`, duration: 8000 })
    }
  } catch (e) {
    online.value = false
    testResult.value = { provider: '', model: '', ok: false, error: (e as Error).message }
    ElMessage.error((e as Error).message)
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

function onReset() {
  messages.value = []
  ElMessage.success('已清空对话')
}

async function onSaveFile(k: string) {
  const path = identity.value?.files?.[k]?.path
  if (!path) return
  saving.value = k
  try {
    await saveIdentityFile(path, fileDraft[k] ?? '')
    ElMessage.success('已保存，下一句话就生效')
    await loadIdentity()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = null
  }
}

onMounted(async () => {
  try {
    await Promise.all([loadIdentity(), loadModels(), loadProviders()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
})
</script>

<style scoped>
.chat-page { display: grid; grid-template-columns: 1fr 380px; gap: 16px; align-items: start; }
.chat-card { display: flex; flex-direction: column; height: calc(100vh - 130px); }
.chat-head { display: flex; align-items: center; justify-content: space-between; }
.who { display: flex; align-items: center; gap: 10px; }
.avatar { background: #409eff; font-size: 15px; }
.name-line { display: flex; align-items: baseline; gap: 8px; }
.pos { color: #86909c; font-size: 12px; }
.model-line { color: #a9aeb8; font-size: 12px; display: flex; align-items: center; gap: 6px; }
.head-actions { display: flex; gap: 4px; }

.messages { flex: 1; overflow-y: auto; padding: 4px 4px 12px; }
.empty { text-align: center; padding: 80px 20px; }
.empty-title { font-size: 16px; color: #4e5969; margin-bottom: 10px; }
.empty-hint { color: #86909c; font-size: 13px; line-height: 1.9; }

.msg { display: flex; gap: 10px; margin-bottom: 16px; }
.msg.user { flex-direction: row-reverse; }
.msg-avatar { flex: 0 0 28px; background: #f2f3f5; color: #4e5969; font-size: 12px; }
.msg.user .msg-avatar { background: #409eff; color: #fff; }
.bubble { max-width: 76%; background: #f7f8fa; border-radius: 8px; padding: 10px 12px; }
.msg.user .bubble { background: #ecf5ff; }
.intent-line { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.intent-reason { color: #a9aeb8; font-size: 11px; }
.text { white-space: pre-wrap; word-break: break-word; font-size: 14px; line-height: 1.75; color: #1d2129; }

.composer { border-top: 1px solid #f2f3f5; padding-top: 12px; }
.composer-right { display: flex; align-items: center; justify-content: space-between; margin-top: 8px; }
.hint { color: #a9aeb8; font-size: 12px; }

.side { display: flex; flex-direction: column; gap: 16px; }
.card-hd { display: flex; align-items: baseline; gap: 8px; }
.tiny { color: #a9aeb8; font-size: 12px; }
.tip { color: #a9aeb8; font-size: 12px; margin-top: 8px; line-height: 1.7; }
.opt { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.opt-note { color: #a9aeb8; font-size: 11px; }
.file-meta { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.file-meta code { font-size: 11px; color: #86909c; background: #f7f8fa; padding: 2px 6px; border-radius: 3px; }
.file-actions { margin-top: 8px; text-align: right; }
.field { margin-bottom: 10px; }
.field-lb { display: block; font-size: 12px; color: #86909c; margin-bottom: 4px; }
.test-row { display: flex; align-items: center; gap: 10px; margin-top: 10px; }
.test-rst { font-size: 12px; color: #67c23a; }
.test-rst.bad { color: #f56c6c; word-break: break-all; }
.dlg-tip { margin-top: 10px; font-size: 12px; color: #86909c; line-height: 1.8; }
.dlg-tip code { background: #f7f8fa; padding: 1px 5px; border-radius: 3px; }
</style>
