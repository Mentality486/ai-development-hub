<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, MagicStick, EditPen } from '@element-plus/icons-vue'
import {
  getIdentity, listIdentityModels, switchIdentityModel, selfTest, saveIdentityFile,
  listProviders, switchProvider, saveProvider, deleteProvider, addModel, deleteModel,
  listProviderPresets, discoverModels, testProvider, forgetProviderKey,
  listProviderModels, setModelEnabled,
  renameIdentity,
  type IdentityView, type ModelItem, type ProviderItem, type SelfTestResult,
  type ProviderPreset, type DiscoveredModel, type ProviderModel, type ProviderTestResult
} from '@/api/identity'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
/** 只有团队长能建/改「团队共用」的接入点。前端藏开关只是少一次白跑，后端照样拦。 */
const canToggleShared = computed(() => auth.teamLead)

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

/**
 * 接入点表单。
 *
 * editingProvider 非空表示在改已有那条 —— 此时 keyInput 留空代表"不动原来的 key"，
 * 而不是"把 key 清空"。这两件事在接口层是靠"传没传 apiKey 这个键"区分的，
 * 所以提交时要用 hasKeyInput 判断，不能只看字符串空不空。
 */
const editingProvider = ref<string | null>(null)
const presets = ref<ProviderPreset[]>([])
const pForm = reactive({
  provider: '',
  displayName: '',
  baseUrl: '',
  apiKeyEnv: '',
  modelPrefix: '',
  presetKey: '',
  apiKey: '',
  /**
   * 团队共用。默认 false —— 新建的接入点归自己私有。
   *
   * 默认值必须是 false 而不是 true：勾上的话，一个人把自己付钱的 key
   * 建成全团队共用，别人用掉的额度会算在他头上，而他根本没打算这样。
   * 要让别人用是显式动作。
   */
  shared: false
})
const mForm = reactive({ provider: '', modelId: '', displayName: '', note: '' })

/** 拉模型清单的结果：用户勾哪些、要不要保存。 */
const discoverDlg = ref(false)
const discovering = ref(false)
const discovered = ref<DiscoveredModel[]>([])
const picked = ref<Record<string, boolean>>({})
const discoverError = ref('')
/** 拉清单时用的那份配置（保存时要原样带上，否则换了表单就对不上）。 */
const discoverTarget = reactive({ baseUrl: '', modelPrefix: '' })

/** 连通性测试的结果，按"只试不存"的语义单独放，不覆盖已有的 selfTest 结果。 */
const providerTest = ref<ProviderTestResult | null>(null)
const testingProvider = ref(false)

/** 某个供应商下的全部模型（含停用），给"管理模型"弹窗用。 */
const allModels = ref<ProviderModel[]>([])
const modelsDlg = ref(false)
const modelsDlgProvider = ref('')
const loadingModels = ref(false)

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

async function loadPresets() {
  try {
    presets.value = await listProviderPresets()
  } catch {
    // 预设只是"帮忙把地址填对"的便利，取不到就把选择框留空，不影响手填
    presets.value = []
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
  void loadPresets()
  resetProviderForm()
}

/** 清空表单，回到"新增"状态。 */
function resetProviderForm() {
  editingProvider.value = null
  providerTest.value = null
  Object.assign(pForm, {
    provider: '', displayName: '', baseUrl: '', apiKeyEnv: '', modelPrefix: '',
    presetKey: '', apiKey: '', shared: false
  })
}

/** 点「编辑」：把已有那条灌进表单，标识不可改（它是主键，改了等于新建）。 */
function onEditProvider(row: ProviderItem) {
  editingProvider.value = row.provider
  providerTest.value = null
  Object.assign(pForm, {
    provider: row.provider,
    displayName: row.displayName,
    baseUrl: row.baseUrl,
    apiKeyEnv: row.apiKeyEnv ?? '',
    modelPrefix: row.modelPrefix ?? '',
    presetKey: row.presetKey ?? '',
    apiKey: '',
    shared: row.shared === true
  })
}

/**
 * 选预设：只填地址与标识，不碰用户已经输入的密钥。
 *
 * 这里不自动去拉模型清单 —— 用户可能还没填 key，拉了必然失败，
 * 一进弹窗先看到一条红字会让人以为是自己填错了。
 */
function onPickPreset(key: string) {
  const p = presets.value.find((x) => x.presetKey === key)
  if (!p) return
  pForm.presetKey = key
  if (p.baseUrl) pForm.baseUrl = p.baseUrl
  if (p.displayName && (!pForm.displayName || pForm.displayName === p.displayName)) {
    pForm.displayName = p.displayName
  }
}

/**
 * 拉取模型清单。
 *
 * 地址与 key 都允许留空 —— 空的话后端拿库里已存的补齐，
 * 所以"我只想看看这个已有接入点下有哪些模型"不需要重新输一遍 key。
 */
async function onDiscover() {
  const base = pForm.baseUrl.trim()
  if (!base && !editingProvider.value && !pForm.provider.trim()) {
    ElMessage.warning('先填接口地址')
    return
  }
  discovering.value = true
  discoverError.value = ''
  try {
    const r = await discoverModels({
      provider: pForm.provider.trim() || undefined,
      baseUrl: base || undefined,
      apiKey: pForm.apiKey.trim() || undefined,
      modelPrefix: pForm.modelPrefix.trim() || undefined
    })
    discovered.value = r.items
    discoverTarget.baseUrl = base
    discoverTarget.modelPrefix = pForm.modelPrefix.trim()
    // 默认全选：用户点「拉取」就是想"把这家能用的都加进来"。
    const sel: Record<string, boolean> = {}
    for (const m of r.items) sel[m.modelId] = true
    picked.value = sel
    discoverDlg.value = true
  } catch (e) {
    discoverError.value = (e as Error).message
    ElMessage.error(discoverError.value)
  } finally {
    discovering.value = false
  }
}

/** 把勾选的模型写进库。接入点必须先存在 —— 模型表挂在它下面。 */
async function onSaveDiscovered() {
  const chosen = discovered.value.filter((m) => picked.value[m.modelId])
  if (chosen.length === 0) {
    ElMessage.warning('一个都没勾')
    return
  }
  savingProvider.value = true
  try {
    // 表单里没填的字段要沿用它现在的值，不能拿空串覆盖。
    //
    // 「对一个已有接入点点拉取模型、勾完直接保存」是最常见的路径 —— 那次操作里
    // 显示名和密钥变量名都是空的，照直提交会把「DeepSeek」改成「deepseek」，
    // 还会把 apiKeyEnv 清成 null。后者更狠：key 本来是环境变量给的，
    // 清掉之后就变成"没有可用密钥"，下次对话直接报错，而用户以为自己只是加了两个模型。
    const exist = providers.value.find((p) => p.provider === pForm.provider.trim())
    await saveProvider({
      provider: pForm.provider.trim(),
      displayName: pForm.displayName.trim() || exist?.displayName || pForm.provider.trim(),
      baseUrl: discoverTarget.baseUrl || pForm.baseUrl.trim() || exist?.baseUrl || '',
      apiKeyEnv: pForm.apiKeyEnv.trim() || exist?.apiKeyEnv || null,
      modelPrefix: discoverTarget.modelPrefix || exist?.modelPrefix || null,
      presetKey: pForm.presetKey || exist?.presetKey || null,
      // 只有真的输入过才传这个键：不传 = 不动已有的 key
      ...(pForm.apiKey.trim() ? { apiKey: pForm.apiKey.trim() } : {}),
      models: chosen.map((m) => ({
        modelId: m.modelId,
        displayName: m.displayName || m.modelId,
        contextWindow: m.contextWindow ?? undefined
      }))
    })
    ElMessage.success(`已保存接入点，加进 ${chosen.length} 个模型`)
    discoverDlg.value = false
    providerDlg.value = false
    resetProviderForm()
    await Promise.all([loadProviders(), loadModels()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingProvider.value = false
  }
}

/**
 * 只试不存：用表单里这套配置打一次真实调用。
 *
 * 走完整 /chat/completions 而不是只拉 /models ——「列表能拉、推理不能跑」
 * 是额度耗尽与分组未授权时的常见状态，只看列表会给出虚假的通过。
 */
async function onTestProvider() {
  if (!pForm.baseUrl.trim() && !editingProvider.value) {
    ElMessage.warning('先填接口地址')
    return
  }
  testingProvider.value = true
  providerTest.value = null
  try {
    providerTest.value = await testProvider({
      provider: pForm.provider.trim() || undefined,
      baseUrl: pForm.baseUrl.trim() || undefined,
      apiKey: pForm.apiKey.trim() || undefined,
      modelPrefix: pForm.modelPrefix.trim() || undefined
    })
  } catch (e) {
    providerTest.value = { ok: false, error: (e as Error).message }
  } finally {
    testingProvider.value = false
  }
}

async function onSaveProvider() {
  const key = pForm.provider.trim()
  if (!key || !pForm.displayName.trim() || !pForm.baseUrl.trim()) {
    ElMessage.warning('三项必填：标识、显示名、接口地址')
    return
  }
  savingProvider.value = true
  try {
    await saveProvider({
      provider: key,
      displayName: pForm.displayName.trim(),
      baseUrl: pForm.baseUrl.trim(),
      apiKeyEnv: pForm.apiKeyEnv.trim() || null,
      modelPrefix: pForm.modelPrefix.trim() || null,
      presetKey: pForm.presetKey || null,
      // 归属：只有团队长勾得动这个开关（表单里对非团队长隐藏）。
      // 传 false 而不是省略：编辑时省略表示"别动归属"，新增时后端按私有处理。
      ...(canToggleShared.value || editingProvider.value ? { shared: pForm.shared } : {}),
      ...(pForm.apiKey.trim() ? { apiKey: pForm.apiKey.trim() } : {})
    })
    ElMessage.success(editingProvider.value ? `已更新 ${key}` : `已保存 ${key}，点「拉取模型」把它的模型加进来`)
    await loadProviders()
    if (!editingProvider.value) {
      // 新增之后留在弹窗里，让用户接着拉模型；改完之后直接关掉
      const saved = key
      resetProviderForm()
      pForm.provider = saved
      pForm.displayName = providers.value.find((p) => p.provider === saved)?.displayName ?? ''
      pForm.baseUrl = providers.value.find((p) => p.provider === saved)?.baseUrl ?? ''
    } else {
      providerDlg.value = false
      resetProviderForm()
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingProvider.value = false
  }
}

/** 清掉页面填的 key，回落到 deploy/.env。 */
async function onForgetKey(row: ProviderItem) {
  try {
    await ElMessageBox.confirm(
      `清掉「${row.displayName}」在页面上填的 key？清完会回到 deploy/.env 里那个（如果那也空着，这个接入点就切不过去）。`,
      '清掉 key', { type: 'warning', confirmButtonText: '清掉', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await forgetProviderKey(row.provider)
    ElMessage.success('已清除')
    await loadProviders()
  } catch (e) {
    ElMessage.error((e as Error).message)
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

// ---- 管理这家接入点下的模型（含已停用）

async function onOpenModels(row: ProviderItem) {
  modelsDlgProvider.value = row.provider
  modelsDlg.value = true
  await reloadAllModels()
}

async function reloadAllModels() {
  loadingModels.value = true
  try {
    const rows = await listProviderModels(modelsDlgProvider.value)
    // 后端把 enabled 从 tinyint 读出来是数字 1/0，不是布尔。
    // 直接喂给 el-switch 会出现「明明已启用，开关却显示关着」——
    // 因为 el-switch 用 === 比较 active-value(true)，1 !== true 就判成关。
    // 这里统一成布尔，页面上的开关才和库里的状态一致。
    allModels.value = rows.map((m) => ({ ...m, enabled: isOn(m.enabled) }))
  } catch {
    allModels.value = []
  } finally {
    loadingModels.value = false
  }
}

/** 1 / '1' / true 都算开。后端字段类型不统一时靠它兜住。 */
function isOn(v: unknown): boolean {
  return v === true || v === 1 || v === '1'
}

/**
 * 启停一个模型。
 *
 * 停用而不是删除：删掉之后模型 ID 就没了记录，下次还得重新打听。
 * 停用只是从下拉里拿掉，随时能开回来。
 */
async function onToggleModel(m: ProviderModel, enabled: boolean) {
  // 先就地改，再发请求。el-switch 绑的是 :model-value（不是 v-model），
  // 不先改的话，点下去这一刻界面纹丝不动，要等请求回来重拉列表才动 ——
  // 网络慢一点就像"点了没反应"，用户会连点好几下。
  m.enabled = enabled
  try {
    await setModelEnabled(m.provider, m.modelId, enabled)
    ElMessage.success(enabled ? `已启用 ${m.displayName}` : `已停用 ${m.displayName}`)
    await Promise.all([reloadAllModels(), loadModels(), loadProviders()])
  } catch (e) {
    ElMessage.error((e as Error).message)
    await reloadAllModels()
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
    // 「管理模型」弹窗里也能删，所以这个弹窗的清单也得跟着刷 ——
    // 不刷的话删完那一行还在，再点一次会报"没有这个模型"。
    const refresh: Promise<unknown>[] = [loadModels(), loadProviders()]
    if (modelsDlg.value) refresh.push(reloadAllModels())
    await Promise.all(refresh)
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
                  :disabled="!p.usable || !p.keyPresent || p.modelCount === 0"
                >
                  <div class="opt">
                    <span>{{ p.displayName }}</span>
                    <span class="opt__note">
                      <template v-if="!p.usable">同事的，用不了</template>
                      <template v-else-if="!p.keyPresent">缺密钥</template>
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
            <b v-if="currentProvider?.apiKeyEnv">环境变量 {{ currentProvider.apiKeyEnv }} 没有值</b>
            <b v-else>这个接入点还没有可用的 API Key</b>
            点「管理接入点 → 编辑」把 Key 填上就立刻能用，不用改 <code>deploy/.env</code>、不用重启。
            <template v-if="currentProvider?.apiKeyEnv">
              也可以继续用 <code>deploy/.env</code> 里那个变量。
            </template>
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
              <!--
                原来这里写「加一个」，看不出来是加模型还是加接入点 —— 上面那条
                「加入口点」和它是两件事。改成说清楚加什么、怎么加。
              -->
              <button class="link" @click="openModelDlg">手动加一个模型</button>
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
    <el-dialog v-model="providerDlg" title="大模型接入点" width="1040px" @closed="resetProviderForm">
      <p class="dlg-tip">
        任何 OpenAI 兼容的接口都能接。选一家预设、把它的 API Key 粘进来、点「拉取模型」勾几个，
        就能用 —— 不用改 <code>deploy/.env</code>，也不用重启。Key 在库里是加密存的，
        页面上只回显前四位和后四位。
      </p>

      <el-table :data="providers" size="small" empty-text="还没有接入点">
        <el-table-column prop="displayName" label="名称" width="120" show-overflow-tooltip />
        <el-table-column label="归属" width="82">
          <template #default="{ row }">
            <span v-if="row.shared" class="pill pill--sm">公用</span>
            <span v-else-if="row.owned" class="pill pill--sm pill--ok">我的</span>
            <span v-else class="pill pill--sm">同事的</span>
          </template>
        </el-table-column>
        <el-table-column prop="baseUrl" label="接口地址" min-width="150" show-overflow-tooltip />
        <el-table-column label="密钥" width="150">
          <template #default="{ row }">
            <template v-if="row.keyPresent">
              <span class="mono">{{ row.keyMasked }}</span>
              <span class="pill pill--sm">{{ row.keySource === 'PAGE' ? '页面' : '环境' }}</span>
            </template>
            <span v-else class="bad">未配置</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="78">
          <template #default="{ row }">
            <span v-if="row.current" class="pill pill--ok">在用</span>
            <span v-else-if="!row.keyPresent" class="pill pill--bad">缺密钥</span>
            <span v-else-if="row.modelCount === 0" class="pill pill--warn">无模型</span>
            <span v-else class="pill">可用</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="212" align="right">
          <template #default="{ row }">
            <!--
              同事私有的接入点：团队长看得见（排查"他的对话为什么 401"），
              但改不了 —— 后端也会拒。这里禁用是为了不让人白点一次再被拒。

              宽度：编辑(28) 模型(28) 清key(40) 删除(28) + 三个 el-button 之间的
              默认 12px 间距，实际需要 200 出头。给 212 是让"清 key"不换行 ——
              换行会把整行撑高一倍，表格看上去像坏了。
            -->
            <el-button link size="small" :disabled="!row.shared && !row.owned" @click="onEditProvider(row)">
              编辑
            </el-button>
            <el-button link size="small" :disabled="!row.shared && !row.owned" @click="onOpenModels(row)">
              模型
            </el-button>
            <el-button
              v-if="row.hasOwnKey"
              link
              size="small"
              :disabled="!row.shared && !row.owned"
              @click="onForgetKey(row)"
            >
              清 key
            </el-button>
            <el-button
              link
              type="danger"
              size="small"
              :disabled="row.current || (!row.shared && !row.owned)"
              @click="onDeleteProvider(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="dlg-sub">
        {{ editingProvider ? `编辑「${editingProvider}」` : '新增一个' }}
        <el-button v-if="editingProvider" link size="small" @click="resetProviderForm">改成新增</el-button>
      </div>

      <el-form :model="pForm" label-width="100px" size="small">
        <el-form-item v-if="!editingProvider" label="选一家">
          <el-select
            v-model="pForm.presetKey"
            placeholder="常见服务商，选完自动填地址"
            style="width: 100%"
            @change="onPickPreset"
          >
            <el-option
              v-for="p in presets"
              :key="p.presetKey"
              :value="p.presetKey"
              :label="p.displayName"
            >
              <div class="opt">
                <span>{{ p.displayName }}</span>
                <span class="opt__note mono">{{ p.baseUrl }}</span>
              </div>
            </el-option>
          </el-select>
        </el-form-item>

        <el-form-item label="标识">
          <el-input
            v-model="pForm.provider"
            :disabled="!!editingProvider"
            placeholder="小写字母数字，如 deepseek / moonshot / myrelay"
          />
          <div class="field-hint">主键，存进库之后不能再改。改了就是另一个接入点。</div>
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="pForm.displayName" placeholder="下拉里看到的名字，如 DeepSeek" />
        </el-form-item>
        <el-form-item label="接口地址">
          <el-input v-model="pForm.baseUrl" placeholder="https://api.deepseek.com/v1（到 /v1 为止，不要带 /chat/completions）" />
        </el-form-item>
        <el-form-item label="API Key">
          <el-input
            v-model="pForm.apiKey"
            type="password"
            show-password
            autocomplete="new-password"
            :placeholder="editingProvider ? '留空 = 不改现在这把' : 'sk-... 粘进来就行，加密存库'"
          />
          <div class="field-hint">
            <template v-if="editingProvider">留空表示沿用已有的 key。想清掉页面这把、回落到环境变量，去列表里点「清 key」。</template>
            <template v-else>存在库里的是 AES-GCM 密文，主密钥在 <code>~/ai-hub/runtime/master.key</code>。换机器要一并带走。</template>
          </div>
        </el-form-item>
        <el-form-item label="模型前缀">
          <el-input v-model="pForm.modelPrefix" placeholder="留空即可。少数中转要求模型名带前缀（如 openrouter 的 anthropic/）" />
        </el-form-item>
        <el-form-item label="密钥变量名">
          <el-input v-model="pForm.apiKeyEnv" placeholder="可留空。填了则页面没 Key 时回落到这个环境变量" />
        </el-form-item>
        <!--
          归属。只有团队长看得到这个开关 —— 普通成员建的接入点一律私有。
          不给他这个开关，是因为"把自己的 key 变成全团队公用"是个不可撤销
          的决定（用掉的额度回不来），不该出现在一个顺手就能点到的位置。
        -->
        <el-form-item v-if="canToggleShared" label="归属">
          <el-switch v-model="pForm.shared" active-text="团队共用" inactive-text="只有我用" />
          <div class="field-hint">
            <template v-if="pForm.shared">
              所有成员都能看到、都能切过去用。<b>用掉的额度会算在这把 Key 上。</b>
            </template>
            <template v-else>私有的：只有你能看见和使用，团队长能看见（排查问题）但改不了。</template>
          </div>
        </el-form-item>
      </el-form>

      <div class="dlg-actions">
        <el-button :loading="discovering" @click="onDiscover">拉取模型</el-button>
        <el-button :loading="testingProvider" @click="onTestProvider">测一下能不能用</el-button>
      </div>
      <!--
        这两个按钮长得像，作用完全不同，左边那个还是"会改东西"的。
        以前只靠按钮文字猜，用户点了「拉取模型」发现弹出一个勾选清单、
        保存后又多出几个模型，容易以为是"测试"。这里把差别写在按钮下面。
      -->
      <div class="act-hint">
        <p>
          <b>拉取模型</b>：拿上面填的 Key 去问这家服务「你有哪些模型」，勾几个一次性加进来。
          <b>会写入</b> —— 保存后这些模型就出现在「我用哪个脑子」的下拉里。
        </p>
        <p>
          <b>测一下能不能用</b>：用这套配置真发一句话过去，只验证不保存。改了 Key 或地址先点它。
        </p>
      </div>

      <div v-if="providerTest" class="probe" :class="providerTest.ok ? 'probe--ok' : 'probe--bad'">
        <span class="probe__dot" />
        <div class="probe__text">
          <b v-if="providerTest.ok">
            通了 · {{ providerTest.model }} · {{ providerTest.elapsedMs }}ms · 它回了「{{ providerTest.reply }}」
          </b>
          <b v-else>不通</b>
          <p v-if="!providerTest.ok">{{ providerTest.error }}</p>
        </div>
      </div>
      <p v-if="discoverError" class="dlg-err">{{ discoverError }}</p>

      <template #footer>
        <el-button @click="providerDlg = false">关闭</el-button>
        <el-button type="primary" :loading="savingProvider" @click="onSaveProvider">
          {{ editingProvider ? '保存修改' : '保存' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 拉回来的模型，勾哪些入库 -->
    <el-dialog v-model="discoverDlg" title="这家能用的模型" width="620px">
      <p class="dlg-tip">
        从接口的 <code>/models</code> 拉回来的。勾上要用的，取消勾的不会入库。
        同一个模型重复拉取不会产生重复行。
      </p>
      <el-table :data="discovered" size="small" max-height="380" empty-text="这家返回了空的模型清单">
        <el-table-column width="46">
          <template #default="{ row }">
            <el-checkbox v-model="picked[row.modelId]" />
          </template>
        </el-table-column>
        <el-table-column label="显示名" min-width="180">
          <template #default="{ row }">{{ row.displayName || row.modelId }}</template>
        </el-table-column>
        <el-table-column label="模型 ID" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.modelId }}</span>
            <!--
              服务端返回的 id 不带前缀、而这家要求带时才标出来。
              不标的话用户会以为库里存的也是这个串，选它对话却 400。
            -->
            <span v-if="row.needPrefix" class="pill pill--sm pill--warn">保存时补前缀</span>
          </template>
        </el-table-column>
        <el-table-column label="上下文" width="104" align="right">
          <template #default="{ row }">
            <span v-if="row.contextWindow" class="mono">{{ Math.round(row.contextWindow / 1000) }}K</span>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="discoverDlg = false">取消</el-button>
        <el-button type="primary" :loading="savingProvider" @click="onSaveDiscovered">
          保存接入点并加 {{ Object.values(picked).filter(Boolean).length }} 个模型
        </el-button>
      </template>
    </el-dialog>

    <!-- 管理某家的全部模型（含停用） -->
    <el-dialog v-model="modelsDlg" :title="`模型 · ${modelsDlgProvider}`" width="720px">
      <p class="dlg-tip">
        停用只是从下拉里拿掉，随时能开回来 —— 比删掉再重填安全。
        正在用的那个不能停用，得先切到别的。
      </p>
      <el-table v-loading="loadingModels" :data="allModels" size="small" max-height="400" empty-text="这家还没登记模型">
        <el-table-column label="启用" width="96">
          <template #default="{ row }">
            <!--
              这里必须用 current 而不是 row.current 之外再多做判断：
              开关值来自 allModels，已在 reloadAllModels 里统一成布尔。
              disabled 只对"当前正在用的这一个"生效 —— 停用它等于把
              自己脚下的地板拆了，切过去之前它是不能关的。
            -->
            <el-switch
              :model-value="row.enabled"
              :disabled="row.current"
              size="small"
              @change="(v: boolean | string | number) => onToggleModel(row, !!v)"
            />
            <span v-if="row.current" class="switch-note">在用</span>
          </template>
        </el-table-column>
        <el-table-column prop="displayName" label="模型" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ row.displayName }}</span>
            <span v-if="!row.enabled && !row.current" class="dim"> · 已停用，下拉里看不到</span>
          </template>
        </el-table-column>
        <el-table-column label="ID" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.modelId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="上下文" width="94" align="right">
          <template #default="{ row }">
            <span v-if="row.contextWindow" class="mono">{{ Math.round(row.contextWindow / 1000) }}K</span>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="96" align="right">
          <template #default="{ row }">
            <!--
              停用的模型删掉是不可逆的：ID 得重新打听。但总有一眼看错的垃圾行
              （试过一次就再没用的中转别称），得给它一个出口。在用的不许删。
            -->
            <el-button
              link
              type="danger"
              size="small"
              :disabled="row.current"
              @click="onDeleteModel(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="modelsDlg = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- 加模型弹窗 -->
    <el-dialog v-model="modelDlg" title="加一个模型" width="480px">
      <el-form :model="mForm" label-width="88px" size="small">
        <el-form-item label="接入点">
          <el-select v-model="mForm.provider" style="width: 100%">
            <el-option v-for="p in providers.filter((x) => x.usable)" :key="p.provider" :value="p.provider" :label="p.displayName" />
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
.pill--sm {
  font-size: 10px;
  padding: 0 4px;
  margin-left: 4px;
}
.bad {
  font-size: 11px;
  color: var(--danger-dark);
}

/* 表单里输入框下面那行灰字：说明"这个字段为空会怎样" */
.field-hint {
  margin-top: 2px;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.6;
}
.field-hint code {
  padding: 0 3px;
  border-radius: 3px;
  background: var(--bg-subtle);
  font-family: var(--font-mono);
}

/* 弹窗里的动作行：拉模型 / 测一下，两个按钮并排 */
.dlg-actions {
  display: flex;
  gap: var(--space-2);
  margin-top: var(--space-2);
}
.dlg-err {
  margin: var(--space-2) 0 0;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--danger-bg);
  border: 1px solid var(--border-danger);
  font-size: var(--text-xs);
  color: var(--danger-dark);
  line-height: 1.6;
  word-break: break-word;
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
/* 开关旁的小字说明。不用 pill，是因为 pill 有边框会把 12px 的行撑高。 */
.switch-note {
  margin-left: 6px;
  font-size: 11px;
  color: var(--ink-400);
  vertical-align: middle;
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

/*
  接入点弹窗底部两个按钮的说明。
  左边那个会写入数据库，右边那个只验证 —— 长得像，后果不同，
  所以不能只靠按钮文字区分。
*/
.act-hint {
  margin: 6px 0 2px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--bg-subtle, #fafafa);
  border: 1px solid var(--line-200, #eee);
}
.act-hint p {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--ink-500, #666);
}
.act-hint p + p {
  margin-top: 4px;
}
.act-hint b {
  color: var(--ink-700, #333);
  font-weight: 600;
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
