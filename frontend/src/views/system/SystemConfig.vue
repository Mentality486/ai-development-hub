<template>
  <div class="page">
    <el-alert
      v-if="!canManage"
      type="info"
      show-icon
      :closable="false"
      title="你只有查看权限"
      description="修改配置需要 setting:manage 权限。当前显示的是实际生效的取值。"
      style="margin-bottom: 16px"
    />

    <el-row :gutter="16">
      <el-col :xs="24" :lg="15">
        <el-card v-for="grp in groups" :key="grp.key" shadow="never" class="grp-card">
          <template #header>
            <div class="grp-head">
              <div>
                <span class="grp-title">{{ grp.title }}</span>
                <span class="grp-sub">{{ grp.desc }}</span>
              </div>
            </div>
          </template>

          <el-table :data="rowsOf(grp.key)" style="width: 100%">
            <el-table-column label="配置项" min-width="200">
              <template #default="{ row }">
                <div class="item-label">{{ row.label }}</div>
                <div class="item-hint">{{ row.hint }}</div>
              </template>
            </el-table-column>

            <el-table-column label="当前生效" width="110" align="center">
              <template #default="{ row }">
                <span class="eff-val">{{ effectiveOf(row.settingKey) }}</span>
                <span class="eff-unit">{{ unitOf(row.settingKey) }}</span>
              </template>
            </el-table-column>

            <el-table-column label="调整" width="220">
              <template #default="{ row }">
                <div class="edit-row">
                  <el-input-number
                    v-model="draft[row.settingKey]"
                    :min="row.minVal ?? 0"
                    :max="row.maxVal ?? 999999"
                    :step="1"
                    :disabled="!canManage || savingKey === row.settingKey"
                    controls-position="right"
                    style="width: 110px"
                  />
                  <!--
                    没有改动时整组按钮都不显示，而不是显示成禁用态。
                    Element Plus 的禁用 link 按钮是浅蓝色，视觉上和可点的几乎一样，
                    用户会反复点它然后疑惑"为什么没反应"。留白比灰按钮表意更准。
                  -->
                  <template v-if="isDirty(row)">
                    <el-button
                      type="primary"
                      link
                      :disabled="!canManage"
                      :loading="savingKey === row.settingKey"
                      @click="onSaveOne(row)"
                    >
                      保存
                    </el-button>
                    <el-button
                      link
                      :disabled="savingKey === row.settingKey"
                      @click="draft[row.settingKey] = Number(row.settingVal)"
                    >
                      撤回
                    </el-button>
                  </template>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="范围" width="110" align="center">
              <template #default="{ row }">
                <span class="range">{{ row.minVal ?? '-' }} ~ {{ row.maxVal ?? '-' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="9">
        <el-card shadow="never" class="grp-card">
          <template #header><span class="grp-title">改了会怎样</span></template>
          <div class="note">
            <p v-for="(n, i) in notes" :key="i" class="note-item">
              <span class="note-key">{{ n.key }}</span>
              <span class="note-text">{{ n.text }}</span>
            </p>
          </div>
        </el-card>

        <el-card shadow="never" class="grp-card">
          <template #header><span class="grp-title">不在这个页面里的配置</span></template>
          <div class="note">
            <p class="note-text">
              端口、数据库地址、Redis 地址、密钥的环境变量名都不在这里。改了它们等于换一套部署形态，
              需要改 <code>deploy/.env</code> 或 <code>application-dev.yml</code> 后重启服务，
              放成页面上的输入框只会让人以为点一下就能换库。
            </p>
            <p class="note-text">
              调度权重在<a class="link" @click="gotoDispatch">「调度规则」</a>页 —— 那边有合计校验，
              在这里改单项会卡在合计不为 100 的中间态。
            </p>
            <p class="note-text">
              AI 的模型接入点、人格文件在<a class="link" @click="gotoIdentity">「AI 身份」</a>页。
            </p>
          </div>
        </el-card>
      </el-col>
    </el-row>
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
}

function unitOf(key: string) {
  return UNIT[key] ?? ''
}

/** 草稿和库里的值不同才算改过 —— 否则"保存"按钮一直亮着，用户不知道有没有生效。 */
function isDirty(row: SettingItem) {
  const d = draft[row.settingKey]
  return d !== undefined && d !== Number(row.settingVal)
}

const notes = [
  {
    key: '审计保留',
    text: '调小只会让定时任务下次少删几天，不会立刻删；已经删掉的日志不会回来。调大之前先想清楚磁盘还有多少。',
  },
  {
    key: '审批有效期',
    text: '只影响之后新建的单子，已经在等的那几张按建单时的值到期。调太短的风险是单子还没人看见就作废，执行方一直挂着等。',
  },
  {
    key: '执行硬超时',
    text: '这是兜底闸门，比「调度规则」里的单步超时优先级更低（谁先到用谁）。设得比单步超时还小，等于单步超时形同虚设。',
  },
  {
    key: '记忆注入',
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
      (i) => i.groupName === 'system' || i.groupName === 'memory',
    )
    effective.value = (r.effective ?? {}) as unknown as Record<string, number>
    for (const i of items.value) {
      // 草稿只初始化一次：reload 时如果用户正在改别的项，不能把他的输入冲掉
      if (draft[i.settingKey] === undefined) {
        draft[i.settingKey] = Number(i.settingVal)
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
  padding: 4px;
}

.grp-card {
  margin-bottom: 16px;
  border-radius: 10px;
}

.grp-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
}

.grp-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--ink-900);
}

.grp-sub {
  margin-left: 10px;
  font-size: 12px;
  color: var(--ink-500);
}

.item-label {
  font-size: 13px;
  color: var(--ink-900);
}

.item-hint {
  margin-top: 2px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--ink-500);
}

.eff-val {
  font-size: 15px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: var(--ink-900);
}

.eff-unit {
  margin-left: 2px;
  font-size: 12px;
  color: var(--ink-500);
}

.edit-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.range {
  font-size: 12px;
  color: #a8aeb8;
  font-variant-numeric: tabular-nums;
}

.note {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.note-item {
  margin: 0;
  display: flex;
  gap: 8px;
  align-items: flex-start;
}

.note-key {
  flex: none;
  width: 76px;
  font-size: 12px;
  font-weight: 600;
  color: #4c5566;
}

.note-text {
  margin: 0;
  flex: 1;
  font-size: 12px;
  line-height: 1.7;
  color: #5f6674;
}

.note-text code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--ink-100);
  font-size: 11px;
}

.link {
  color: #2f6fed;
  cursor: pointer;
}
</style>
