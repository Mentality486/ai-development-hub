<template>
  <div class="page">
    <div v-if="!canManage" class="notice">
      你只有查看权限。修改配置需要 <code>setting:manage</code> 权限 —— 下面显示的是实际生效的取值。
    </div>

    <div class="layout">
      <div class="layout__main">
        <section v-for="grp in groups" :key="grp.key" class="panel">
          <header class="panel__head">
            <div>
              <h2 class="panel__title">{{ grp.title }}</h2>
              <p class="panel__sub">{{ grp.desc }}</p>
            </div>
          </header>

          <div class="rows">
            <div v-for="row in rowsOf(grp.key)" :key="row.settingKey" class="row" :class="{ 'is-dirty': isDirty(row) }">
              <div class="row__text">
                <div class="row__label">
                  {{ row.label }}
                  <span class="row__range">{{ row.minVal ?? '—' }}~{{ row.maxVal ?? '—' }}</span>
                </div>
                <div class="row__hint">{{ row.hint }}</div>
              </div>

              <div class="row__eff">
                <span class="eff">{{ effectiveOf(row.settingKey) }}</span>
                <span class="eff__unit">{{ unitOf(row.settingKey) }}</span>
              </div>

              <div class="row__edit">
                <!--
                  布尔项用开关，不用数字框。
                  `memory.auto.enabled` 存的是 '1'/'0'，如果也走 el-input-number，
                  用户看到的是一个能填 0~999999 的数字框 —— 填 2 会发生什么没人知道
                  （实际只有非 0 算开）。开关把语义收窄成只有两种合法状态。
                -->
                <el-switch
                  v-if="isBoolean(row)"
                  v-model="boolDraft[row.settingKey]"
                  :disabled="!canManage || savingKey === row.settingKey"
                  :loading="savingKey === row.settingKey"
                  inline-prompt
                  active-text="开"
                  inactive-text="关"
                  @change="(v: any) => onSaveBool(row, Boolean(v))"
                />
                <el-input-number
                  v-else
                  v-model="draft[row.settingKey]"
                  :min="row.minVal ?? 0"
                  :max="row.maxVal ?? 999999"
                  :step="1"
                  size="small"
                  :disabled="!canManage || savingKey === row.settingKey"
                  controls-position="right"
                  style="width: 108px"
                />
                <!--
                  没有改动时整组按钮都不显示，而不是显示成禁用态。
                  Element Plus 的禁用 link 按钮是浅蓝色，视觉上和可点的几乎一样，
                  用户会反复点它然后疑惑"为什么没反应"。留白比灰按钮表意更准。
                -->
                <template v-if="isDirty(row)">
                  <el-button
                    type="primary"
                    size="small"
                    :disabled="!canManage"
                    :loading="savingKey === row.settingKey"
                    @click="onSaveOne(row)"
                  >
                    保存
                  </el-button>
                  <el-button size="small" text @click="draft[row.settingKey] = Number(row.settingVal)">
                    撤回
                  </el-button>
                </template>
              </div>
            </div>
          </div>
        </section>
      </div>

      <aside class="layout__side">
        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">改了会怎样</h2>
          </header>
          <div class="note">
            <p v-for="(n, i) in notes" :key="i">
              <b>{{ n.key }}</b>{{ n.text }}
            </p>
          </div>
        </section>

        <section class="panel">
          <header class="panel__head">
            <h2 class="panel__title">不在这个页面里的配置</h2>
          </header>
          <div class="note">
            <p>
              端口、数据库地址、Redis 地址、密钥的环境变量名都不在这里。改了它们等于换一套部署形态，
              需要改 <code>deploy/.env</code> 或 <code>application-dev.yml</code> 后重启服务，
              放成页面上的输入框只会让人以为点一下就能换库。
            </p>
            <p>
              调度权重在<a class="link" @click="gotoDispatch">「调度规则」</a>页 —— 那边有合计校验，
              在这里改单项会卡在合计不为 100 的中间态。
            </p>
            <p>AI 的模型接入点、人格文件在<a class="link" @click="gotoIdentity">「AI 身份」</a>页。</p>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listSettings, updateSetting, type SettingItem } from '@/api/setting'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const router = useRouter()

const canManage = computed(() => auth.can('setting:manage'))

const groups = [
  {
    key: 'system',
    title: '运行与保留',
    desc: '影响后台自己的行为，改完下一次触发就按新值走',
  },
  {
    key: 'memory',
    title: '记忆注入',
    desc: '决定每次对话时 AI 能"想起"多少内容，直接影响上下文占用',
  },
  {
    key: 'chat',
    title: '对话分流',
    desc: '决定一句话是被当成闲聊、查状态，还是派给 Agent 去干活',
  },
]

/** 生效值。后端算好回显，前端不重复一套兜底逻辑。 */
const effective = ref<Record<string, number>>({})

/** 编辑中的草稿。和 settingVal 分开，用户没点保存时库里不该变。 */
const draft = reactive<Record<string, number>>({})

const items = ref<SettingItem[]>([])
const loading = ref(false)
const savingKey = ref('')

const saving = computed(() => savingKey.value !== '')

function rowsOf(group: string) {
  return items.value.filter((i) => i.groupName === group)
}

/** 键名 → 生效值。后端回显用驼峰，这里做一次映射。 */
const EFFECTIVE_MAP: Record<string, string> = {
  'system.audit.retention-days': 'auditRetentionDays',
  'system.approval.expire-minutes': 'approvalExpireMinutes',
  'system.agent.run-timeout-minutes': 'agentRunTimeoutMinutes',
  'memory.recall.per-scope': 'memoryPerScope',
  'memory.recall.item-chars': 'memoryItemChars',
  'memory.recall.total-chars': 'memoryTotalChars',
  // 自动沉淀的两个新键。布尔项也走这张表：回显的是"实际生效值"，
  // 与表里存的 '1' 不完全是一回事（表里写 1 但开关逻辑变了，也该显示真实状态）。
  'memory.auto.enabled': 'memoryAutoEnabled',
  'memory.auto.min-chars': 'memoryAutoMinChars',
  'intent.llm.enabled': 'intentLlmEnabled',
}

function effectiveOf(key: string) {
  const field = EFFECTIVE_MAP[key]
  return field ? (effective.value[field] ?? '-') : '-'
}

const UNIT: Record<string, string> = {
  'system.audit.retention-days': '天',
  'system.approval.expire-minutes': '分',
  'system.agent.run-timeout-minutes': '分',
  'memory.recall.per-scope': '条',
  'memory.recall.item-chars': '字',
  'memory.recall.total-chars': '字',
  'memory.auto.min-chars': '字',
}

function unitOf(key: string) {
  return UNIT[key] ?? ''
}

/**
 * 布尔项（valType=BOOLEAN）：存 '1'/'0'，用开关而不是数字框改。
 *
 * 用数字框的后果是能填 2、-1、999，而代码只判"非 0 即开"——
 * 界面允许输入的值和真正有含义的值对不上，用户会以为自己配错了什么。
 */
function isBoolean(row: SettingItem) {
  return row.valType === 'BOOLEAN'
}

/** 开关的草稿值。与数字草稿分开存，两种类型不混在一个 Record 里。 */
const boolDraft = ref<Record<string, boolean>>({})

/** 开关一拨就立刻保存：开关没有"确认"这一步，再要求点保存很别扭。 */
async function onSaveBool(row: SettingItem, next: boolean) {
  if (!canManage.value) return
  const before = boolDraft.value[row.settingKey]
  savingKey.value = row.settingKey
  try {
    await updateSetting(row.settingKey, next ? '1' : '0', row.settingVal)
    ElMessage.success(`「${row.label}」已${next ? '打开' : '关掉'}`)
    await reload()
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || '保存失败')
    // 失败要把开关拨回去：界面显示"已开"而库里还是关的，比不给开关更糟
    boolDraft.value[row.settingKey] = before ?? false
  } finally {
    // 用空串复位而不是 null：savingKey 是 ref('') 推断出的 string
    savingKey.value = ''
  }
}

/** 草稿和库里的值不同才算改过 —— 否则"保存"按钮一直亮着，用户不知道有没有生效。 */
function isDirty(row: SettingItem) {
  const d = draft[row.settingKey]
  return d !== undefined && d !== Number(row.settingVal)
}

const notes = [
  {
    key: '审计保留：',
    text: '调小只会让定时任务下次少删几天，不会立刻删；已经删掉的日志不会回来。调大之前先想清楚磁盘还有多少。',
  },
  {
    key: '审批有效期：',
    text: '只影响之后新建的单子，已经在等的那几张按建单时的值到期。调太短的风险是单子还没人看见就作废，执行方一直挂着等。',
  },
  {
    key: '执行硬超时：',
    text: '这是兜底闸门，比「调度规则」里的单步超时优先级更低（谁先到用谁）。设得比单步超时还小，等于单步超时形同虚设。',
  },
  {
    key: '记忆注入：',
    text: '三项是乘数关系：每层条数 × 单条字数 决定总量，总字数上限再从总量里砍。体系化的做法是先调总字数，观察对话质量后再动条数。',
  },
]

function gotoDispatch() {
  router.push('/dispatch-rules')
}

function gotoIdentity() {
  router.push('/identity')
}

async function reload() {
  loading.value = true
  try {
    // 只要 system 与 memory 两组，但 effective 是全量的，所以不带 group 拉回来自己筛。
    // 带 group 会让后端只算那一组的 items，effective 仍是全量，反而更绕。
    const r = await listSettings()
    items.value = r.items.filter(
      (i) => i.groupName === 'system' || i.groupName === 'memory' || i.groupName === 'chat',
    )
    effective.value = (r.effective ?? {}) as unknown as Record<string, number>
    for (const i of items.value) {
      // 草稿只初始化一次：reload 时如果用户正在改别的项，不能把他的输入冲掉
      if (draft[i.settingKey] === undefined) {
        draft[i.settingKey] = Number(i.settingVal)
      }
      // 布尔项单独一份草稿。同样只初始化一次，且读的是表里的 '1'/'0'，
      // 不是 effective 里的布尔 —— 那个是"实际生效值"，用作用户输入的回填会
      // 在"表里 1、实际 false"时把开关显示成关，而用户并没有关过它
      if (i.valType === 'BOOLEAN' && boolDraft.value[i.settingKey] === undefined) {
        boolDraft.value[i.settingKey] = i.settingVal === '1' || i.settingVal === 'true'
      }
    }
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || '读取配置失败')
  } finally {
    loading.value = false
  }
}

async function onSaveOne(row: SettingItem) {
  const next = draft[row.settingKey]
  if (next === undefined || Number.isNaN(next)) return
  savingKey.value = row.settingKey
  try {
    const fresh = await updateSetting(row.settingKey, String(next), row.settingVal)
    ElMessage.success(`「${row.label}」已改为 ${next}${unitOf(row.settingKey)}`)
    // 保存后刷新生效值：有些项存进去的数和生效的数不一样（比如 0 会被兜底成默认值），
    // 只看表格里的 settingVal 会让用户以为改成功了
    await reload()
    void fresh
  } catch (e: any) {
    ElMessage.error(e?.response?.data?.message || '保存失败')
    // 失败不能把草稿留在非法值上，否则用户再点一次还是同一个错
    draft[row.settingKey] = Number(row.settingVal)
  } finally {
    savingKey.value = ''
  }
}

onMounted(reload)

defineExpose({ loading, saving })
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.notice {
  padding: var(--space-2) var(--space-3);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  font-size: var(--text-xs);
  color: var(--ink-500);
  line-height: 1.7;
}
.notice code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--ink-100);
  font-family: var(--font-mono);
  font-size: 11px;
}

.layout {
  display: grid;
  grid-template-columns: minmax(0, 1.6fr) minmax(0, 1fr);
  gap: var(--space-3);
  align-items: start;
}
.layout__main,
.layout__side {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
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
  gap: var(--space-2);
  margin-bottom: var(--space-3);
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
  line-height: 1.6;
}

/* 两行一组改成"一行一项"的清单：每项右侧对齐 生效值 / 输入框 / 按钮，
   比表格少一层网格线，扫读更快 */
.row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 88px 210px;
  align-items: center;
  gap: var(--space-3);
  padding: 10px 0;
}
.row + .row {
  border-top: 1px dashed var(--border);
}
/* 改过的那行左侧加一道竖线，一眼知道"这行还没保存" */
.row.is-dirty {
  position: relative;
}
.row.is-dirty::before {
  content: '';
  position: absolute;
  left: -8px;
  top: 8px;
  bottom: 8px;
  width: 2px;
  border-radius: 2px;
  background: var(--brand-500);
}

.row__label {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: var(--text-sm);
  font-weight: 550;
  color: var(--ink-800);
}
.row__range {
  font-size: 10px;
  font-weight: 400;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
  padding: 0 5px;
  border-radius: 3px;
  background: var(--bg-subtle);
}
.row__hint {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.55;
  color: var(--ink-400);
}

.row__eff {
  text-align: right;
  white-space: nowrap;
}
.eff {
  font-size: var(--text-md);
  font-weight: 650;
  color: var(--ink-900);
  font-variant-numeric: tabular-nums;
}
.eff__unit {
  margin-left: 2px;
  font-size: 11px;
  color: var(--ink-400);
}

.row__edit {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

.note p {
  margin: 0 0 10px;
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-600);
}
.note p:last-child {
  margin-bottom: 0;
}
.note b {
  color: var(--ink-800);
}
.note code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--ink-100);
  font-family: var(--font-mono);
  font-size: 11px;
}
.link {
  color: var(--brand-600);
  cursor: pointer;
}
.link:hover {
  text-decoration: underline;
}

@media (max-width: 1180px) {
  .layout {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 780px) {
  .row {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-2);
  }
  .row__eff {
    text-align: left;
  }
  .row__edit {
    justify-content: flex-start;
  }
}
</style>
