<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, MagicStick } from '@element-plus/icons-vue'
import {
  getIdentity, listIdentityModels, switchIdentityModel, selfTest, saveIdentityFile,
  listProviders, switchProvider, saveProvider, deleteProvider, addModel, deleteModel,
  type IdentityView, type ModelItem, type ProviderItem, type SelfTestResult
} from '@/api/identity'

const identity = ref<IdentityView | null>(null)
const modelList = ref<ModelItem[]>([])
const providers = ref<ProviderItem[]>([])
const loading = ref(false)
const switching = ref(false)
const testing = ref(false)
const testResult = ref<SelfTestResult | null>(null)
const saving = ref<string | null>(null)

/**
 * 人格文件是否只读。
 *
 * 判断依据是后端给的 owned，不是"有没有登录"：
 * 登录了但系统给的是兜底身份时，后端 writeFileFor 会用 writablePathFor 拒绝写入，
 * 前端再把输入框放开就成了骗人 —— 用户改完点保存，弹一个红条，白改一遍。
 */
const readonly = computed(() => identity.value?.owned === false)

const activeFile = ref('profile')
const fileDraft = reactive<Record<string, string>>({})
/** 只在第一次加载时灌草稿，之后用户改到一半不能被后台刷新冲掉。 */
const draftReady = ref(false)

const providerDlg = ref(false)
const savingProvider = ref(false)
const modelDlg = ref(false)
const savingModel = ref(false)

const pForm = reactive({ provider: '', displayName: '', baseUrl: '', apiKeyEnv: '', modelPrefix: '' })
const mForm = reactive({ provider: '', modelId: '', displayName: '', note: '' })

/**
 * 人格文件的完整清单。
 *
 * 项目需求列了六个文件，但 HubIdentity 只持久化了前三个路径。
 * 这里如实按"后端真有路径的"来列 —— 列一个后端不认的 tab，
 * 用户改完点保存会静默失败，比少一个 tab 糟得多。
 */
const FILE_KEYS = ['profile', 'personality', 'rules'] as const
const FILE_META: Record<string, { label: string; hint: string }> = {
  profile: { label: '职责', hint: '我是谁、管什么、不管什么。写清楚边界，避免我什么都敢接。' },
  personality: { label: '性格', hint: '说话什么调子。写"直接给结论、不铺垫"比写"专业高效"有用。' },
  rules: { label: '规则', hint: '不允许违反的底线。这些会被原样拼进每次对话的 system prompt。' }
}

const currentProvider = computed(() => providers.value.find((p) => p.provider === identity.value?.llmProvider))
const currentModels = computed(() => modelList.value.filter((m) => m.provider === identity.value?.llmProvider))
const keyMissing = computed(() => !!currentProvider.value && !currentProvider.value.keyPresent)

// ------------------------------------------------------------------ 加载

async function loadIdentity(silent = false) {
  if (!silent) loading.value = true
  try {
    const data = await getIdentity()
    identity.value = data
    if (!data.initialized) return
    for (const k of FILE_KEYS) {
      const c = data.files?.[k]?.content
      // 一旦开始编辑就不再覆盖用户的草稿
      if (!draftReady.value || fileDraft[k] === undefined) fileDraft[k] = c ?? ''
    }
    draftReady.value = true
  } catch (e) {
    if (!silent) ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function loadModels() {
  try {
    const m = await listIdentityModels()
    modelList.value = m.items
  } catch {
    modelList.value = []
  }
}

async function loadProviders() {
  try {
    const p = await listProviders()
    providers.value = p.items
  } catch {
    // 供应商清单拿不到时静默降级：模型下拉仍可用，不至于整页打不开
    providers.value = []
  }
}

async function reloadAll(silent = false) {
  await Promise.all([loadIdentity(silent), loadModels(), loadProviders()])
}

onMounted(() => reloadAll())

// ------------------------------------------------------------------ 切供应商 / 模型

async function onSwitchProvider(v: string) {
  if (!v || v === identity.value?.llmProvider) return
  switching.value = true
  try {
    const r = await switchProvider(v)
    ElMessage.success(`已切到 ${v}，模型 ${r.llmModel}`)
    await reloadAll(true)
    await onSelfTest(true)
  } catch (e) {
    ElMessage.error({ message: (e as Error).message, duration: 8000 })
    // 失败要把下拉框显示回滚到真实状态，否则界面会停在用户选的那个值上骗人
    await reloadAll(true)
  } finally {
    switching.value = false
  }
}

async function onSwitchModel(v: string) {
  if (!v) return
  switching.value = true
  try {
    const r = await switchIdentityModel(v)
    ElMessage.success(`已切到 ${r.llmModel}`)
    await loadIdentity(true)
    await onSelfTest(true)
  } catch (e) {
    ElMessage.error((e as Error).message)
    await loadIdentity(true)
  } finally {
    switching.value = false
  }
}

async function onSelfTest(silent = false) {
  testing.value = true
  try {
    const r = await selfTest()
    testResult.value = r
    if (r.ok) {
      if (!silent) ElMessage.success(`连通正常（${r.usedModel}，${r.durationMs}ms）`)
    } else if (!silent) {
      ElMessage.error({ message: r.error || '自检失败', duration: 10000 })
    }
  } catch (e) {
    testResult.value = { provider: '', model: '', ok: false, error: (e as Error).message }
    if (!silent) ElMessage.error((e as Error).message)
  } finally {
    testing.value = false
  }
}

// ------------------------------------------------------------------ 人格文件

async function onSaveFile(k: string) {
  const f = identity.value?.files?.[k]
  if (!f) return
  saving.value = k
  try {
    await saveIdentityFile(f.path, fileDraft[k] ?? '')
    ElMessage.success(`${FILE_META[k]?.label ?? k}已保存，下一句话就生效`)
    // 保存后重新拉一次 systemPrompt，让下面的预览同步
    await loadIdentity(true)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = null
  }
}

function onResetFile(k: string) {
  fileDraft[k] = identity.value?.files?.[k]?.content ?? ''
  ElMessage.info('已还原为文件里的内容')
}

// ------------------------------------------------------------------ 接入点

function openProviderDlg() {
  providerDlg.value = true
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
    ElMessage.success(`已保存 ${pForm.provider}，去 deploy/.env 加密钥后重启才能用`)
    Object.assign(pForm, { provider: '', displayName: '', baseUrl: '', apiKeyEnv: '', modelPrefix: '' })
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
      '删除接入点', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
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

function openModelDlg() {
  mForm.provider = identity.value?.llmProvider ?? providers.value[0]?.provider ?? ''
  mForm.modelId = ''
  mForm.displayName = ''
  mForm.note = ''
  modelDlg.value = true
}

async function onSaveModel() {
  if (!mForm.provider || !mForm.modelId.trim()) {
    ElMessage.warning('要先选接入点、填模型 ID')
    return
  }
  savingModel.value = true
  try {
    await addModel({
      provider: mForm.provider,
      modelId: mForm.modelId.trim(),
      displayName: mForm.displayName.trim() || undefined,
      note: mForm.note.trim() || undefined
    })
    ElMessage.success('已添加')
    modelDlg.value = false
    await Promise.all([loadModels(), loadProviders()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingModel.value = false
  }
}

async function onDeleteModel(m: ModelItem) {
  try {
    await ElMessageBox.confirm(`删除模型「${m.displayName}」？`, '删除模型',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await deleteModel(m.provider, m.modelId)
    ElMessage.success('已删除')
    await Promise.all([loadModels(), loadProviders()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}
</script>

<template>
  <div v-loading="loading" class="page">
    <el-alert
      v-if="identity && !identity.initialized"
      type="warning"
      :closable="false"
      show-icon
      title="AI 身份尚未初始化"
      description="数据库里还没有 hub_identity 记录。检查 V8 迁移是否执行过。"
    />

    <template v-else-if="identity">
      <el-alert
        v-if="identity.owned === false"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
        title="这是系统兜底身份，不属于任何账号"
        description="你现在看到的是升级前那套公用身份。它的人格文件不能在页面上改 —— 改了会让所有还没自己身份的人一起变。切到自己的账号再进这一页，系统会给你建一份独立的。"
      />

      <div class="grid">
        <!-- 左：身份卡 -->
        <el-card shadow="never">
          <template #header><b>我是谁</b></template>
          <div class="who">
            <div class="avatar">{{ (identity.name || '?').slice(0, 1) }}</div>
            <div class="who-text">
              <div class="who-name">{{ identity.name }}</div>
              <div class="who-pos">{{ identity.position }}</div>
              <div class="who-no">
                工号 {{ identity.employeeNo }}
                <el-tag v-if="identity.status" size="small" effect="plain" style="margin-left: 6px">
                  {{ identity.status }}
                </el-tag>
              </div>
            </div>
          </div>
          <el-divider />
          <el-descriptions :column="1" size="small" border>
            <el-descriptions-item label="微信身份">
              {{ identity.channelIdentity || '未绑定' }}
            </el-descriptions-item>
            <el-descriptions-item label="当前接入点">
              {{ currentProvider?.displayName || identity.llmProvider || '—' }}
            </el-descriptions-item>
            <el-descriptions-item label="当前模型">
              {{ identity.llmModel || '—' }}
            </el-descriptions-item>
          </el-descriptions>
          <el-alert
            v-if="identity.channelIdentity"
            type="info"
            :closable="false"
            style="margin-top: 12px"
            title="微信身份 ≠ 微信账号"
            description="这是给我分配的展示身份，不是扫码登录用的那个真实微信号。"
          />
        </el-card>

        <!-- 中：模型 -->
        <el-card shadow="never">
          <template #header>
            <div class="card-hd">
              <b>我用哪个脑子</b>
              <el-button link type="primary" size="small" @click="openProviderDlg">
                管理接入点
              </el-button>
            </div>
          </template>

          <div class="field">
            <span class="field-lb">接入点</span>
            <el-select
              :model-value="identity.llmProvider ?? ''"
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
              :model-value="identity.llmModel ?? ''"
              style="width: 100%"
              :loading="switching"
              @change="onSwitchModel"
            >
              <el-option v-for="m in currentModels" :key="m.modelId" :value="m.modelId" :label="m.displayName">
                <div class="opt">
                  <span>{{ m.displayName }}</span>
                  <span class="opt-note">{{ m.note ?? '' }}</span>
                </div>
              </el-option>
            </el-select>
          </div>

          <el-alert
            v-if="keyMissing"
            type="error"
            :closable="false"
            show-icon
            style="margin-bottom: 10px"
            :title="`环境变量 ${currentProvider?.apiKeyEnv} 没有值`"
            description="去 deploy/.env 把它填上，然后重启后端。填完这里会自动变成可用。"
          />

          <div class="tip">换完立刻生效，下一句话就用新模型。密钥只从 deploy/.env 读，页面不碰。</div>

          <div class="test-row">
            <el-button size="small" :icon="MagicStick" :loading="testing" @click="onSelfTest(false)">
              测一下通不通
            </el-button>
            <el-button size="small" :icon="Refresh" @click="reloadAll()">刷新</el-button>
          </div>

          <el-alert
            v-if="testResult"
            :type="testResult.ok ? 'success' : 'error'"
            :closable="false"
            show-icon
            style="margin-top: 10px"
            :title="testResult.ok
              ? `通了 · ${testResult.usedModel} · ${testResult.durationMs}ms`
              : '不通'"
            :description="testResult.ok ? undefined : testResult.error"
          />

          <!-- 模型清单 -->
          <el-divider content-position="left">
            该接入点下的模型
            <el-button link type="primary" size="small" style="margin-left: 8px" @click="openModelDlg">
              加一个
            </el-button>
          </el-divider>
          <el-table :data="currentModels" size="small" empty-text="这家还没登记模型">
            <el-table-column prop="displayName" label="模型" min-width="140" />
            <el-table-column prop="modelId" label="ID" min-width="180" show-overflow-tooltip />
            <el-table-column label="" width="70">
              <template #default="{ row }">
                <el-button
                  link
                  type="danger"
                  size="small"
                  :disabled="row.modelId === identity.llmModel"
                  @click="onDeleteModel(row)"
                >
                  删除
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </div>

      <!-- 人格文件 -->
      <el-card shadow="never" style="margin-top: 16px">
        <template #header>
          <div class="card-hd">
            <b>我的人格</b>
            <span class="tiny">Markdown 文件，改完点保存立即生效</span>
          </div>
        </template>
        <el-tabs v-model="activeFile">
          <el-tab-pane v-for="k in FILE_KEYS" :key="k" :label="FILE_META[k].label" :name="k">
            <div class="file-meta">
              <code>{{ identity.files?.[k]?.path ?? '（无路径）' }}</code>
              <el-tag v-if="!identity.files?.[k]?.exists" type="warning" size="small">文件不存在</el-tag>
            </div>
            <div class="file-hint">{{ FILE_META[k].hint }}</div>
            <el-input v-model="fileDraft[k]" type="textarea" :rows="16" resize="vertical" :readonly="readonly" />
            <div class="file-actions">
              <el-button
                size="small"
                type="primary"
                :loading="saving === k"
                :disabled="readonly"
                @click="onSaveFile(k)"
              >
                保存
              </el-button>
              <el-button size="small" :icon="Refresh" :disabled="readonly" @click="onResetFile(k)">还原</el-button>
              <span v-if="readonly" class="tiny">只读：这是系统兜底身份</span>
            </div>
          </el-tab-pane>
        </el-tabs>
      </el-card>

      <!-- system prompt 预览 -->
      <el-card shadow="never" style="margin-top: 16px">
        <template #header>
          <div class="card-hd">
            <b>实际下发的 system prompt</b>
            <span class="tiny">这是每次对话真正送给模型的那段前缀</span>
          </div>
        </template>
        <el-input :model-value="identity.systemPrompt ?? ''" type="textarea" :rows="14" readonly />
        <div class="tip">
          人格文件改了，这里立刻变。如果这里和你预期的不一样，问题一定在上面三个文件里。
        </div>
      </el-card>
    </template>

    <!-- 接入点弹窗 -->
    <el-dialog v-model="providerDlg" title="大模型接入点" width="760px">
      <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px">
        任何 OpenAI 兼容的接口都能接。密钥不在这里填 —— 只填"密钥放在哪个环境变量里"，
        真值写在 deploy/.env，重启后端生效。
      </el-alert>

      <el-table :data="providers" size="small">
        <el-table-column prop="displayName" label="名称" width="130" />
        <el-table-column prop="baseUrl" label="接口地址" min-width="200" show-overflow-tooltip />
        <el-table-column prop="apiKeyEnv" label="密钥变量" width="150" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.current" type="success" size="small">在用</el-tag>
            <el-tag v-else-if="!row.keyPresent" type="danger" size="small">缺密钥</el-tag>
            <el-tag v-else type="info" size="small">可用</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="danger" size="small" :disabled="row.current" @click="onDeleteProvider(row)">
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

    <!-- 加模型弹窗 -->
    <el-dialog v-model="modelDlg" title="加一个模型" width="480px">
      <el-form :model="mForm" label-width="90px" size="small">
        <el-form-item label="接入点">
          <el-select v-model="mForm.provider" style="width: 100%">
            <el-option v-for="p in providers" :key="p.provider" :value="p.provider" :label="p.displayName" />
          </el-select>
        </el-form-item>
        <el-form-item label="模型 ID">
          <el-input v-model="mForm.modelId" placeholder="调接口时真正传的那个字符串" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="mForm.displayName" placeholder="留空则用 ID" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="mForm.note" placeholder="如：便宜、快、长上下文" />
        </el-form-item>
      </el-form>
      <div class="dlg-tip">模型 ID 写错的话，选它对话会直接报 400。加完点「测一下通不通」验证。</div>
      <template #footer>
        <el-button @click="modelDlg = false">取消</el-button>
        <el-button type="primary" :loading="savingModel" @click="onSaveModel">添加</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { padding: 4px; }
.grid { display: grid; grid-template-columns: 340px 1fr; gap: 16px; }
@media (max-width: 1100px) { .grid { grid-template-columns: 1fr; } }
.who { display: flex; gap: 14px; align-items: center; }
.avatar {
  width: 56px; height: 56px; border-radius: 50%; background: var(--brand-500); color: var(--bg-surface);
  display: flex; align-items: center; justify-content: center; font-size: 24px; font-weight: 600;
  flex-shrink: 0;
}
.who-name { font-size: 18px; font-weight: 600; }
.who-pos { color: var(--ink-600); font-size: 13px; margin-top: 2px; }
.who-no { color: var(--ink-500); font-size: 12px; margin-top: 4px; }
.card-hd { display: flex; justify-content: space-between; align-items: center; }
.field { margin-bottom: 12px; }
.field-lb { display: block; font-size: 12px; color: var(--ink-500); margin-bottom: 4px; }
.opt { display: flex; justify-content: space-between; gap: 12px; }
.opt-note { color: var(--ink-400); font-size: 12px; }
.tip { color: var(--ink-500); font-size: 12px; margin-top: 6px; line-height: 1.6; }
.tiny { color: var(--ink-400); font-size: 12px; font-weight: normal; }
.test-row { display: flex; gap: 8px; margin-top: 10px; }
.file-meta { margin-bottom: 6px; }
.file-meta code { color: var(--ink-500); font-size: 12px; }
.file-hint { color: var(--ink-600); font-size: 12px; margin-bottom: 8px; }
.file-actions { margin-top: 10px; display: flex; gap: 8px; }
.dlg-tip { color: var(--ink-500); font-size: 12px; margin-top: 10px; line-height: 1.7; }
.dlg-tip code { background: var(--bg-subtle); padding: 1px 4px; border-radius: 3px; }
</style>
