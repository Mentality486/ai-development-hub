<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, MagicStick, EditPen } from '@element-plus/icons-vue'
import {
  getIdentity, listIdentityModels, switchIdentityModel, selfTest, saveIdentityFile,
  listProviders, switchProvider, saveProvider, deleteProvider, addModel, deleteModel,
  renameIdentity,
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

/** 人格文本改动量：有未保存内容时在 tab 上打点，避免用户切走就忘了。 */
const fileDirty = computed(() => {
  const r: Record<string, boolean> = {}
  for (const k of FILE_KEYS) {
    r[k] = draftReady.value && (fileDraft[k] ?? '') !== (identity.value?.files?.[k]?.content ?? '')
  }
  return r
})

// ------------------------------------------------------------------ 改名

/**
 * 改名弹窗。
 *
 * 不做成就地编辑标题：名字影响的不是这一个位置 —— 左侧菜单、对话页标题、
 * 微信回话里的落款都会跟着变。用弹窗能先把"后果"说清楚，再让用户决定。
 */
const nameDlg = ref(false)
const nameDraft = ref('')
const renaming = ref(false)

function openRenameDlg() {
  if (readonly.value) return
  nameDraft.value = identity.value?.name ?? ''
  nameDlg.value = true
}

/**
 * 名字的合法性先在前端拦一道。
 *
 * 后端也会校验（并且才是权威的），这里拦只是为了不让用户为一个一眼能看出的
 * 错误等一次网络往返。规则和后端 validateName 保持一致：非空、≤16 字、无控制字符。
 */
const nameError = computed(() => {
  const n = nameDraft.value.trim()
  if (!n) return '名字不能为空'
  if (n.length > 16) return `已经 ${n.length} 个字了，最多 16 个`
  if (/[\u0000-\u001f\u007f]/.test(n)) return '名字里不能有换行或控制字符'
  if (n === identity.value?.name) return '这和现在的名字一样'
  return ''
})

async function submitRename() {
  if (nameError.value) return
  renaming.value = true
  try {
    const r = await renameIdentity(nameDraft.value.trim())
    ElMessage.success(`以后就叫「${r.name}」了`)
    nameDlg.value = false
    // 回读整份身份：自我介绍、systemPrompt 预览都变了，只改本地 name 会让预览对不上
    await reloadAll(true)
  } catch (e) {
    ElMessage.error({ message: (e as Error).message, duration: 6000 })
  } finally {
    renaming.value = false
  }
}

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
    <!-- 未初始化 -->
    <div v-if="identity && !identity.initialized" class="notice notice--warn">
      <b>AI 身份尚未初始化</b>
      数据库里还没有 <code>hub_identity</code> 记录。检查 V8 迁移是否执行过。
    </div>

    <template v-else-if="identity">
      <div v-if="identity.owned === false" class="notice notice--warn">
        <b>这是系统兜底身份，不属于任何账号</b>
        你现在看到的是升级前那套公用身份。它的人格文件不能在页面上改 ——
        改了会让所有还没自己身份的人一起变。切到自己的账号再进这一页，系统会给你建一份独立的。
      </div>

      <div class="top">
        <!-- 身份卡 -->
        <section class="panel who">
          <div class="who__mark">{{ (identity.name || '?').slice(0, 1) }}</div>
          <div class="who__text">
            <div class="who__name">
              {{ identity.name }}
              <span v-if="identity.status" class="pill">{{ identity.status }}</span>
              <!--
                改名入口放这里而不是"设置"里：这一屏就是"我是谁"，
                名字是它的第一行字。放到别处等于让人猜。
              -->
              <button
                v-if="!readonly"
                class="rename"
                type="button"
                title="给你的 AI 总管换个名字"
                @click="openRenameDlg"
              >
                <el-icon><EditPen /></el-icon>
              </button>
            </div>
            <div class="who__pos">{{ identity.position }}</div>
            <div class="who__meta">
              <span>工号 <b>{{ identity.employeeNo }}</b></span>
              <span class="who__sep">·</span>
              <span>微信身份 <b>{{ identity.channelIdentity || '未绑定' }}</b></span>
            </div>
          </div>
          <!--
            人格三件套的状态放这里（而不是只在下面 tab 上标点）：这一屏是"我是谁"的
            总览，缺哪个文件要能一眼看见 —— 原来要滚到最下面切 tab 才知道。
          -->
          <div class="who__files">
            <div v-for="k in FILE_KEYS" :key="k" class="who__file">
              <span class="who__file-name">{{ FILE_META[k].label }}</span>
              <span v-if="!identity.files?.[k]?.exists" class="pill pill--warn">未创建</span>
              <span v-else class="who__file-ok">
                {{ (identity.files?.[k]?.content ?? '').length }} 字
              </span>
            </div>
          </div>
        </section>

        <!-- 模型卡 -->
        <section class="panel model">
          <header class="panel__head">
            <h2 class="panel__title">我用哪个脑子</h2>
            <div class="panel__act">
              <el-button size="small" :icon="MagicStick" :loading="testing" @click="onSelfTest(false)">
                测一下
              </el-button>
              <el-button size="small" text @click="openProviderDlg">管理接入点</el-button>
            </div>
          </header>

          <div class="pickers">
            <label class="picker">
              <span class="picker__lb">接入点</span>
              <el-select
                :model-value="identity.llmProvider ?? ''"
                size="default"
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
                    <span class="opt__note">
                      <template v-if="!p.keyPresent">缺密钥</template>
                      <template v-else-if="p.modelCount === 0">无模型</template>
                      <template v-else>{{ p.modelCount }} 个模型</template>
                    </span>
                  </div>
                </el-option>
              </el-select>
            </label>

            <label class="picker">
              <span class="picker__lb">模型</span>
              <el-select
                :model-value="identity.llmModel ?? ''"
                size="default"
                :loading="switching"
                @change="onSwitchModel"
              >
                <el-option v-for="m in currentModels" :key="m.modelId" :value="m.modelId" :label="m.displayName">
                  <div class="opt">
                    <span>{{ m.displayName }}</span>
                    <span class="opt__note">{{ m.note ?? '' }}</span>
                  </div>
                </el-option>
              </el-select>
            </label>
          </div>

          <div v-if="keyMissing" class="notice notice--bad notice--inline">
            <b>环境变量 {{ currentProvider?.apiKeyEnv }} 没有值</b>
            去 <code>deploy/.env</code> 把它填上，然后重启后端。填完这里会自动变成可用。
          </div>

          <div v-if="testResult" class="probe" :class="testResult.ok ? 'probe--ok' : 'probe--bad'">
            <span class="probe__dot" />
            <div class="probe__text">
              <b v-if="testResult.ok">通了 · {{ testResult.usedModel }} · {{ testResult.durationMs }}ms</b>
              <b v-else>不通</b>
              <p v-if="!testResult.ok">{{ testResult.error }}</p>
            </div>
          </div>

          <!-- 模型清单 -->
          <div class="models">
            <div class="models__head">
              <span class="models__title">该接入点下的模型</span>
              <button class="link" @click="openModelDlg">加一个</button>
            </div>
            <el-table :data="currentModels" size="small" empty-text="这家还没登记模型">
              <el-table-column prop="displayName" label="模型" min-width="132" />
              <el-table-column prop="modelId" label="ID" min-width="170" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="mono">{{ row.modelId }}</span>
                </template>
              </el-table-column>
              <el-table-column label="" width="60" align="right">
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
            <p class="panel__note">换完立刻生效，下一句话就用新模型。密钥只从 deploy/.env 读，页面不碰。</p>
          </div>
        </section>
      </div>

      <!-- 人格文件 -->
      <section class="panel">
        <header class="panel__head">
          <div>
            <h2 class="panel__title">我的人格</h2>
            <p class="panel__sub">Markdown 文件，改完点保存立即生效</p>
          </div>
          <div class="files">
            <button
              v-for="k in FILE_KEYS"
              :key="k"
              class="file"
              :class="{ 'is-active': activeFile === k, 'is-missing': !identity.files?.[k]?.exists }"
              @click="activeFile = k"
            >
              {{ FILE_META[k].label }}
              <i v-if="fileDirty[k]" class="file__dot" title="有未保存的改动" />
            </button>
          </div>
        </header>

        <div class="file-body">
          <div class="file-body__meta">
            <code class="mono">{{ identity.files?.[activeFile]?.path ?? '（无路径）' }}</code>
            <span v-if="!identity.files?.[activeFile]?.exists" class="pill pill--warn">文件不存在</span>
          </div>
          <p class="file-body__hint">{{ FILE_META[activeFile].hint }}</p>
          <el-input
            v-model="fileDraft[activeFile]"
            type="textarea"
            :rows="16"
            resize="vertical"
            :readonly="readonly"
          />
          <div class="file-body__acts">
            <el-button
              size="small"
              type="primary"
              :loading="saving === activeFile"
              :disabled="readonly || !fileDirty[activeFile]"
              @click="onSaveFile(activeFile)"
            >
              {{ fileDirty[activeFile] ? '保存' : '已保存' }}
            </el-button>
            <el-button
              size="small"
              :icon="Refresh"
              :disabled="readonly || !fileDirty[activeFile]"
              @click="onResetFile(activeFile)"
            >
              还原
            </el-button>
            <span v-if="readonly" class="dim">只读：这是系统兜底身份</span>
          </div>
        </div>
      </section>

      <!-- system prompt 预览 -->
      <section class="panel">
        <header class="panel__head">
          <div>
            <h2 class="panel__title">实际下发的 system prompt</h2>
            <p class="panel__sub">这是每次对话真正送给模型的那段前缀</p>
          </div>
        </header>
        <el-input :model-value="identity.systemPrompt ?? ''" type="textarea" :rows="14" readonly class="prompt" />
        <p class="panel__note">
          人格文件改了，这里立刻变。如果这里和你预期的不一样，问题一定在上面三个文件里。
        </p>
      </section>
    </template>

    <!-- 接入点弹窗 -->
    <el-dialog v-model="providerDlg" title="大模型接入点" width="760px">
      <p class="dlg-tip">
        任何 OpenAI 兼容的接口都能接。密钥不在这里填 —— 只填"密钥放在哪个环境变量里"，
        真值写在 <code>deploy/.env</code>，重启后端生效。
      </p>

      <el-table :data="providers" size="small">
        <el-table-column prop="displayName" label="名称" width="130" />
        <el-table-column prop="baseUrl" label="接口地址" min-width="190" show-overflow-tooltip />
        <el-table-column prop="apiKeyEnv" label="密钥变量" width="146">
          <template #default="{ row }">
            <span class="mono">{{ row.apiKeyEnv }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="96">
          <template #default="{ row }">
            <span class="pill pill--ok" v-if="row.current">在用</span>
            <span class="pill pill--bad" v-else-if="!row.keyPresent">缺密钥</span>
            <span class="pill" v-else>可用</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="76" align="right">
          <template #default="{ row }">
            <el-button link type="danger" size="small" :disabled="row.current" @click="onDeleteProvider(row)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="dlg-sub">新增一个</div>
      <el-form :model="pForm" label-width="92px" size="small">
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
      <p class="dlg-tip">
        新增后要在 <code>deploy/.env</code> 里加一行 <code>密钥变量名=真实密钥</code>，
        然后 <code>bash deploy/stop.sh &amp;&amp; bash deploy/start.sh backend</code> 才能用。
      </p>

      <template #footer>
        <el-button @click="providerDlg = false">关闭</el-button>
        <el-button type="primary" :loading="savingProvider" @click="onSaveProvider">保存</el-button>
      </template>
    </el-dialog>

    <!-- 加模型弹窗 -->
    <el-dialog v-model="modelDlg" title="加一个模型" width="480px">
      <el-form :model="mForm" label-width="88px" size="small">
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
      <p class="dlg-tip">模型 ID 写错的话，选它对话会直接报 400。加完点「测一下」验证。</p>
      <template #footer>
        <el-button @click="modelDlg = false">取消</el-button>
        <el-button type="primary" :loading="savingModel" @click="onSaveModel">添加</el-button>
      </template>
    </el-dialog>

    <!-- 改名 -->
    <el-dialog v-model="nameDlg" title="给你的 AI 总管起个名字" width="440px" @closed="nameDraft = ''">
      <p class="dlg-tip">
        名字会出现在对话开头的自我介绍、微信回复的落款、审批单与任务日志里。
        它不是一个标签 —— 人格文件里的自称也会一起改掉，否则它会照着旧名字自我介绍。
      </p>
      <el-input
        v-model="nameDraft"
        maxlength="16"
        show-word-limit
        placeholder="两个字最好记，比如 小北"
        @keyup.enter="submitRename"
      />
      <p v-if="nameDraft && nameError" class="name-err">{{ nameError }}</p>
      <template #footer>
        <el-button @click="nameDlg = false">取消</el-button>
        <el-button type="primary" :loading="renaming" :disabled="!!nameError" @click="submitRename">
          改叫这个
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 通用提示条 */
.notice {
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-600);
}
.notice b {
  display: block;
  font-size: var(--text-xs);
  margin-bottom: 2px;
}
.notice code {
  padding: 1px 4px;
  border-radius: 3px;
  background: rgba(0, 0, 0, 0.05);
  font-family: var(--font-mono);
  font-size: 11px;
}
.notice--warn {
  background: var(--warning-bg);
  border: 1px solid var(--border-warn);
  color: var(--ink-600);
}
.notice--warn b {
  color: var(--warning-dark);
}
.notice--bad {
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
}
.notice--bad b {
  color: var(--danger-dark);
}
.notice--inline {
  margin-top: var(--space-3);
}

/* ------------------------------------------------------------------ 上半区 */
.top {
  display: grid;
  grid-template-columns: 340px minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}

.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
}
.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
  flex-wrap: wrap;
}
.panel__title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__sub {
  margin: 3px 0 0;
  font-size: 11px;
  color: var(--ink-400);
}
.panel__act {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.panel__note {
  margin: var(--space-3) 0 0;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.7;
}

/* 身份卡：竖向排，40px 渐变方块当头像 */
.who {
  display: grid;
  grid-template-columns: 44px minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}
.who__mark {
  width: 44px;
  height: 44px;
  flex: none;
  border-radius: 12px;
  background: linear-gradient(135deg, var(--brand-500), var(--brand-700));
  color: var(--bg-surface);
  font-size: var(--text-xl);
  font-weight: 650;
  display: grid;
  place-items: center;
}
.who__text {
  min-width: 0;
}
.who__name {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: var(--text-lg);
  font-weight: 650;
  color: var(--ink-900);
  line-height: 1.3;
}
.who__pos {
  font-size: var(--text-xs);
  color: var(--ink-500);
  margin-top: 1px;
}

/* 改名按钮：紧贴名字，但常态不抢注意力 —— 它是一年用两次的动作 */
.rename {
  display: inline-grid;
  place-items: center;
  width: 22px;
  height: 22px;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--ink-300);
  cursor: pointer;
  transition: color 0.15s, background 0.15s;
}
.rename:hover {
  color: var(--brand-600);
  background: var(--brand-50);
}
.rename:focus-visible {
  outline: 2px solid var(--brand-200);
  outline-offset: 1px;
}

.name-err {
  margin: 6px 0 0;
  font-size: var(--text-xs);
  color: var(--danger);
}
.who__meta {
  grid-column: 1 / -1;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  margin-top: var(--space-3);
  padding-top: var(--space-2);
  border-top: 1px dashed var(--border);
  font-size: 11px;
  color: var(--ink-400);
}
.who__meta b {
  color: var(--ink-700);
  font-family: var(--font-mono);
  font-weight: 500;
}
.who__sep {
  color: var(--ink-300);
}

/* 人格三件套状态 */
.who__files {
  grid-column: 1 / -1;
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-top: var(--space-2);
}
.who__file {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  padding: 2px 0;
}
.who__file-name {
  color: var(--ink-500);
}
.who__file-ok {
  color: var(--success-dark);
  font-variant-numeric: tabular-nums;
}

.pill {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-600);
  font-weight: 500;
  white-space: nowrap;
}
.pill--ok {
  background: var(--success-bg);
  color: var(--success-dark);
}
.pill--bad {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.pill--warn {
  background: var(--warning-bg);
  color: var(--warning-dark);
}

/* 接入点 / 模型 两个下拉并排，1600 宽下不至于一列很长 */
.pickers {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-3);
}
.picker {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.picker__lb {
  font-size: 11px;
  color: var(--ink-400);
}
.opt {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.opt__note {
  color: var(--ink-400);
  font-size: 11px;
}

/* 自检结果：一行色条，比 el-alert 省一半高度 */
.probe {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  margin-top: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
}
.probe--ok {
  background: var(--success-bg);
  border: 1px solid var(--border-ok);
}
.probe--bad {
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
}
.probe__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  margin-top: 5px;
  flex: none;
}
.probe--ok .probe__dot {
  background: var(--success);
}
.probe--bad .probe__dot {
  background: var(--danger);
}
.probe--ok b {
  color: var(--success-dark);
}
.probe--bad b {
  color: var(--danger-dark);
}
.probe p {
  margin: 2px 0 0;
  color: var(--ink-600);
  line-height: 1.6;
  word-break: break-word;
}

/* 模型清单 */
.models {
  margin-top: var(--space-4);
  padding-top: var(--space-3);
  border-top: 1px dashed var(--border);
}
.models__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: var(--space-2);
}
.models__title {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-700);
}

/* ------------------------------------------------------------------ 人格文件 */
.files {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.file {
  position: relative;
  padding: 5px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
  background: var(--bg-surface);
  font-size: var(--text-xs);
  color: var(--ink-600);
  cursor: pointer;
  transition: all 0.15s;
}
.file:hover {
  border-color: var(--brand-200);
  color: var(--brand-600);
}
.file.is-active {
  background: var(--brand-50);
  border-color: var(--brand-200);
  color: var(--brand-700);
  font-weight: 600;
}
.file.is-missing {
  border-style: dashed;
}
/* 未保存时右上角一个小蓝点，切走也能看见 */
.file__dot {
  position: absolute;
  top: 3px;
  right: 4px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--brand-500);
}

.file-body__meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 5px;
}
.file-body__meta code {
  font-size: 11px;
  color: var(--ink-400);
  word-break: break-all;
}
.file-body__hint {
  margin: 0 0 var(--space-2);
  font-size: var(--text-xs);
  color: var(--ink-500);
  line-height: 1.6;
}
.file-body__acts {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.prompt :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.75;
  color: var(--ink-700);
  background: var(--bg-subtle);
}

.mono {
  font-family: var(--font-mono);
  font-size: 11px;
}
.dim {
  font-size: 11px;
  color: var(--ink-400);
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
  text-decoration: underline;
}

.dlg-tip {
  margin: 0 0 var(--space-3);
  font-size: var(--text-xs);
  color: var(--ink-500);
  line-height: 1.75;
}
.dlg-tip code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 11px;
}
.dlg-sub {
  margin: var(--space-4) 0 var(--space-2);
  padding-top: var(--space-3);
  border-top: 1px dashed var(--border);
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-700);
}

@media (max-width: 1180px) {
  .top {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 720px) {
  .pickers {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
