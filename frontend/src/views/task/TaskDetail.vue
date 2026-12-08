<template>
  <div v-loading="loading" class="page">
    <!-- 头部：编号、状态、一句话标题、右侧动作。看完这一行就知道这任务什么情况 -->
    <section class="head">
      <div class="head__main">
        <div class="head__line">
          <code class="head__no">{{ task?.taskNo }}</code>
          <span class="pill" :class="'pill--' + statusTone(task?.status || '')">{{ task?.statusLabel }}</span>
          <span class="pill pill--mute">{{ task?.taskTypeLabel }}</span>
          <span class="pill" :class="'pill--' + complexityTone(task?.complexity)">{{ task?.complexityLabel }}</span>
        </div>
        <h1 class="head__title">{{ task?.title || '—' }}</h1>
      </div>
      <div class="head__act">
        <el-button v-if="task && isActive(task.status)" size="small" @click="onPause">暂停</el-button>
        <el-button v-if="task?.status === 'PAUSED'" size="small" @click="onResume">恢复</el-button>
        <el-button
          v-if="task && (isActive(task.status) || task.status === 'PAUSED')"
          size="small"
          class="btn--danger"
          @click="onCancel"
        >取消</el-button>
        <el-button v-if="task && (task.status === 'FAILED' || task.status === 'CANCELLED')" type="primary" size="small" @click="onRetry">
          重试
        </el-button>
        <el-button text size="small" @click="$router.push('/tasks')">返回列表</el-button>
      </div>
    </section>

    <!--
      被审批门拦下的横幅。
      没有它，页面只显示一个"待审批"标签 —— 人不知道在等哪张单、要批什么，
      只能去审批中心一条条翻，翻不到就当任务卡死了。
    -->
    <section v-if="task?.status === 'WAITING_APPROVAL'" class="wait">
      <div class="wait__main">
        <b>停在一步危险操作上，等你点头</b>
        <code class="wait__no">{{ task.pendingApprovalNo || '（单号缺失）' }}</code>
      </div>
      <p class="wait__hint">
        批准后会从这一步继续跑；不批就一直停着。超过时限会转为「已暂停」，之后可以点「恢复」接着来。
      </p>
      <el-button type="primary" size="small" @click="$router.push('/approvals')">去审批中心</el-button>
    </section>

    <div class="cols">
      <div class="col col--main">
        <!-- 用户原话：一字不改地展示，这是判断"AI 有没有跑偏"的基准 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">用户原始需求</h2>
          </div>
          <div class="quote">{{ task?.rawRequirement || '—' }}</div>
        </section>

        <!-- 调度决策：需求强制要记录"为什么选它"，所以放在显眼位置 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">调度决策</h2>
            <span class="panel__note">为什么选这个 Agent、为什么没选别的</span>
          </div>
          <pre class="reason">{{ task?.dispatchReason || '（无）' }}</pre>
          <div v-if="task?.analysisSummary" class="analysis">
            <span class="analysis__lb">分析</span>{{ task.analysisSummary }}
          </div>
        </section>

        <!-- 步骤：带依赖关系，一眼看出哪一步在等哪一步 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">执行步骤</h2>
            <span class="panel__note">{{ task?.steps?.length || 0 }} 步</span>
          </div>
          <el-table :data="task?.steps || []" size="small" empty-text="还没有拆解步骤">
            <el-table-column label="序" prop="seq" width="46">
              <template #default="{ row }">
                <span class="num">{{ row.seq }}</span>
              </template>
            </el-table-column>
            <el-table-column label="步骤" min-width="170">
              <template #default="{ row }">
                <span>{{ row.title }}</span>
                <span v-if="row.dependsOn" class="dep">依赖 #{{ row.dependsOn }}</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="82">
              <template #default="{ row }">
                <span class="pill" :class="'pill--' + stepTone(row.status)">{{ stepLabel(row.status) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="执行记录" width="86">
              <template #default="{ row }">
                <router-link v-if="row.runId" :to="`/agents/console?run=${runNoOf(row.runId)}`" class="link">
                  查看
                </router-link>
                <span v-else class="dash">—</span>
              </template>
            </el-table-column>
            <el-table-column label="结论" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="cell-note">{{ row.outputSummary || row.errorMessage || '—' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </section>

        <!-- 验收结果：编译/测试/AI 自己的结论 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">验收结果</h2>
            <span class="panel__note">Agent 说完成不等于完成</span>
          </div>

          <div class="gates">
            <div class="gate">
              <span class="gate__lb">编译</span>
              <span class="pill" :class="'pill--' + gateTone(task?.buildResult)">{{ gateLabel(task?.buildResult) }}</span>
            </div>
            <div class="gate">
              <span class="gate__lb">测试</span>
              <span class="pill" :class="'pill--' + gateTone(task?.testResult)">{{ gateLabel(task?.testResult) }}</span>
            </div>
            <!-- diffStat 本身已经带了"改动文件 N 个"这类文字，这里不再加标签，否则读起来是"改动 改动文件 1 个" -->
            <div class="gate">
              <span class="gate__v">{{ task?.diffStat || '没有改动' }}</span>
            </div>
          </div>

          <div v-if="task?.buildResult === 'SKIPPED'" class="notice">
            这个目录不是 Maven 项目，所以编译与测试没有执行（如实记 SKIPPED，不假装通过）。
          </div>
          <div v-if="task?.errorMessage" class="notice notice--bad">{{ task.errorMessage }}</div>
          <div v-if="task?.resultSummary" class="summary">
            <div class="summary__lb">Agent 自己的结论</div>
            <pre class="summary__text">{{ task.resultSummary }}</pre>
          </div>
        </section>

        <!-- 交付物：任务"成功"之后到底留下了什么。
             修的是体检报告 S8：原来整条链路只落一句「改动文件 3 个」，
             diff 全文从不落库，用户拿到的是一个结论而不是能验收的成果。 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">交付物</h2>
            <span class="panel__note">{{ delivery?.available ? '改了什么、留在哪个提交上' : '这次没有归档交付物' }}</span>
            <el-button
              v-if="delivery?.diff"
              text
              size="small"
              class="panel__act"
              @click="showDiff = true"
            >查看 diff</el-button>
          </div>

          <div v-if="!deliveryLoading && !delivery?.available" class="notice">
            {{ delivery?.note || '还没有交付物' }}
          </div>

          <template v-else-if="delivery?.available">
            <div class="gates">
              <div class="gate">
                <span class="gate__lb">改动</span>
                <span class="gate__v">{{ delivery.changeSummary }}</span>
              </div>
              <div class="gate">
                <span class="gate__lb">本地提交</span>
                <span v-if="delivery.commitSha" class="gate__v mono">{{ delivery.commitSha.substring(0, 8) }}</span>
                <span v-else class="gate__v">未提交</span>
              </div>
            </div>

            <div v-if="delivery.commitMessage" class="commit-msg">
              <span class="commit-msg__lb">提交说明</span>
              <code>{{ delivery.commitMessage }}</code>
            </div>
            <div v-if="delivery.diffTruncated" class="notice">
              diff 太长，库里只保留了前 200000 个字符。完整内容在任务分支的提交里。
            </div>

            <!-- 改动文件：等宽字体逐行列出。用 pre 而不是表格：
                 文件名长度差别很大，表格列宽反而会把长路径截断成 "..."
                 而路径一旦被截断就无法复制粘贴去定位。 -->
            <div v-if="delivery.changedFiles" class="files">
              <div class="files__lb">改动的文件（{{ (delivery.changedFiles || '').split('\n').length }} 个）</div>
              <pre class="files__text">{{ delivery.changedFiles }}</pre>
            </div>
          </template>
        </section>

        <el-drawer v-model="showDiff" title="本次任务的 diff" size="72%" direction="rtl">
          <pre class="diff">{{ delivery?.diff || '（空）' }}</pre>
        </el-drawer>

        <!-- 日志给整栏宽度。
             为什么不放在右栏（踩过）：先放在 390px 宽的右栏里，时间戳占 132px、
             类型占 62px，剩不到 200px，一行日志只显示两三个字就折行，
             实际上等于不可读。日志是判断"任务到底怎么跑的"主要依据，必须给足宽度。 -->
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">任务日志</h2>
            <span class="panel__note">共 {{ task?.logs?.length || 0 }} 条</span>
            <el-button text size="small" class="panel__act" @click="load">刷新</el-button>
          </div>
          <div class="log">
            <div v-if="!task?.logs?.length" class="log__empty">还没有日志</div>
            <div v-for="l in task?.logs || []" :key="l.id" class="log__line" :class="'is-' + l.level.toLowerCase()">
              <span class="log__t">{{ fmtTimeShort(l.time) }}</span>
              <span class="log__k">{{ l.type }}</span>
              <span class="log__c">{{ l.content }}</span>
            </div>
          </div>
        </section>
      </div>

      <aside class="col col--side">
        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">任务信息</h2>
          </div>
          <dl class="facts">
            <dt>负责人</dt>
            <dd>{{ primaryAgent ? `${primaryAgent.displayName}（${primaryAgent.agentKey}）` : '—' }}</dd>
            <dt>复核 Agent</dt>
            <dd>{{ reviewerAgent ? reviewerAgent.displayName : '无需复核' }}</dd>
            <dt>作品分支</dt>
            <dd><code class="path">{{ task?.branchName || '—' }}</code></dd>
            <dt>本地提交</dt>
            <dd>
              <code v-if="task?.commitSha" class="path">{{ task.commitSha.substring(0, 8) }}</code>
              <span v-else>—</span>
            </dd>
            <!--
              合并回主分支：三种结果读起来必须不一样。
              SKIPPED 和 FAILED 都"没合进去"，但前者是没开开关（不用管），
              后者是试过没成（要人处理），混在一起显示就会漏掉该处理的单。
            -->
            <dt>合并回主分支</dt>
            <dd>
              <span class="pill" :class="'pill--' + mergeTone(task?.mergeStatus)">{{ mergeLabel(task?.mergeStatus) }}</span>
              <code v-if="task?.mergeSha" class="path">{{ task.mergeSha.substring(0, 8) }}</code>
              <div v-if="task?.mergeNote" class="fact-note">{{ task.mergeNote }}</div>
              <div v-if="canMergeManually" class="fact-note">
                <el-button link type="primary" size="small" :loading="merging" @click="onMerge">
                  现在合并
                </el-button>
              </div>
            </dd>
            <dt>工作目录</dt>
            <dd>
              <code class="path">{{ task?.worktreePath || '—' }}</code>
              <div v-if="task?.worktreeCleanedAt" class="fact-note">
                已于 {{ fmtTime(task.worktreeCleanedAt) }} 回收，改动保留在分支上
              </div>
            </dd>
            <dt>创建</dt>
            <dd class="num">{{ fmtTime(task?.createdAt) }}</dd>
            <dt>开始</dt>
            <dd class="num">{{ fmtTime(task?.startedAt) }}</dd>
            <dt>结束</dt>
            <dd class="num">{{ fmtTime(task?.finishedAt) }}</dd>
            <dt>重试</dt>
            <dd class="num">{{ task?.retryCount }} / {{ task?.maxRetry }}</dd>
          </dl>
        </section>

        <section class="panel">
          <div class="panel__head">
            <h2 class="panel__title">参战 Agent</h2>
            <span class="panel__note">{{ task?.agents?.length || 0 }} 个</span>
          </div>
          <div v-if="!task?.agents?.length" class="blank">还没有分配</div>
          <div v-for="a in task?.agents || []" :key="a.id" class="agent">
            <div class="agent__row">
              <span class="agent__name">{{ agentName(a.agentId) }}</span>
              <span class="pill" :class="a.role === 'PRIMARY' ? 'pill--brand' : 'pill--mute'">
                {{ a.role === 'PRIMARY' ? '主执行' : a.role === 'REVIEWER' ? '复核' : '协助' }}
              </span>
              <span class="pill" :class="'pill--' + agentStatusTone(a.status)">{{ agentStatusLabel(a.status) }}</span>
              <span class="agent__score">{{ a.score }}<i>分</i></span>
            </div>
            <div v-if="a.scoreDetail" class="agent__detail">{{ a.scoreDetail }}</div>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  cancelTask,
  getTask,
  getTaskDelivery,
  isActive,
  mergeTask,
  pauseTask,
  resumeTask,
  retryTask,
  type MergeStatus,
  type TaskDeliveryView,
  type TaskDetailView
} from '@/api/task'
import { listAgents, type AgentView } from '@/api/agent'
import { fmtTime } from '@/utils/time'

const route = useRoute()

const task = ref<TaskDetailView | null>(null)
const agents = ref<AgentView[]>([])
const loading = ref(false)

/**
 * 交付物 + diff 抽屉的开关。
 *
 * `changeSummary` 是给模板用的展示字段：后端分别给了增删行数，
 * 但模板里做 `?? 0` 的字符串拼接会读成一串 `null`，所以在加载时算好。
 */
const delivery = ref<(TaskDeliveryView & { changeSummary?: string }) | null>(null)
const deliveryLoading = ref(false)
const showDiff = ref(false)

const primaryAgent = computed(() => {
  const a = task.value?.agents?.find((x) => x.role === 'PRIMARY')
  return a ? agents.value.find((x) => x.id === a.agentId) : undefined
})
const reviewerAgent = computed(() => {
  const a = task.value?.agents?.find((x) => x.role === 'REVIEWER')
  return a ? agents.value.find((x) => x.id === a.agentId) : undefined
})

function agentName(id: number): string {
  const a = agents.value.find((x) => x.id === id)
  return a ? a.displayName : `#${id}`
}

/** 日志行左侧只显示时分秒：完整日期在任务信息里已有，这里省下的宽度给正文。 */
function fmtTimeShort(t?: string | null): string {
  if (!t) return ''
  const s = t.replace('T', ' ')
  return s.length > 11 ? s.substring(11, 19) : s
}

function statusTone(s: string): string {
  if (s === 'SUCCESS') return 'ok'
  if (s === 'FAILED') return 'bad'
  if (s === 'PAUSED' || s === 'CANCELLED' || s === 'BLOCKED') return 'warn'
  if (isActive(s)) return 'brand'
  return 'mute'
}

function complexityTone(c?: string | null): string {
  if (c === 'COMPLEX') return 'bad'
  if (c === 'MEDIUM') return 'warn'
  return 'mute'
}

function stepLabel(s: string): string {
  return ({ PENDING: '未开始', RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败', SKIPPED: '跳过' } as Record<string, string>)[s] || s
}

function stepTone(s: string): string {
  if (s === 'SUCCESS') return 'ok'
  if (s === 'FAILED') return 'bad'
  if (s === 'RUNNING') return 'brand'
  return 'mute'
}

function agentStatusLabel(s: string): string {
  return ({ ASSIGNED: '已分配', RUNNING: '执行中', DONE: '已完成', FAILED: '失败',
    CANCELLED: '随任务取消', SKIPPED: '未参与' } as Record<string, string>)[s] || s
}

function agentStatusTone(s: string): string {
  if (s === 'DONE') return 'ok'
  if (s === 'FAILED') return 'bad'
  if (s === 'RUNNING') return 'brand'
  return 'mute'
}

function gateLabel(v?: string | null): string {
  if (!v) return '待执行'
  return ({ SUCCESS: '通过', FAILED: '未通过', SKIPPED: '未执行' } as Record<string, string>)[v] || v
}

function gateTone(v?: string | null): string {
  if (v === 'SUCCESS') return 'ok'
  if (v === 'FAILED') return 'bad'
  if (v === 'SKIPPED') return 'warn'
  return 'mute'
}

/** runId 是自增主键，runNo 是 RUN-10000+id，这里换算成可点的链接。 */
function runNoOf(runId: number): string {
  return `RUN-${10000 + runId}`
}

async function load() {
  loading.value = true
  try {
    task.value = await getTask(route.params.taskNo as string)
    if (!agents.value.length) {
      const r = await listAgents()
      agents.value = r.items
    }
    // 交付物单独拉：它可能带着几万行 diff，和任务详情分开请求
    // 才不会拖慢上面那些立刻要看的内容。
    loadDelivery()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function loadDelivery() {
  deliveryLoading.value = true
  try {
    const d = await getTaskDelivery(route.params.taskNo as string)
    const n = (d.changedFiles || '').split('\n').filter((x) => x.trim()).length
    delivery.value = d.available
      ? { ...d, changeSummary: `${n} 个文件（+${d.addedLines ?? 0}/-${d.deletedLines ?? 0}）` }
      : d
  } catch (e) {
    // 交付物拉不到不该让整页报错——任务本身的信息已经显示出来了。
    delivery.value = { available: false, note: e instanceof Error ? e.message : '交付物加载失败' }
  } finally {
    deliveryLoading.value = false
  }
}

async function onCancel() {
  if (!task.value) return
  try {
    await ElMessageBox.confirm('确认取消？正在执行的 Agent 会被中断。', '取消任务', { type: 'warning' })
  } catch {
    return
  }
  try {
    await cancelTask(task.value.taskNo)
    ElMessage.success('已取消')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '取消失败')
  }
}

async function onPause() {
  if (!task.value) return
  try {
    await pauseTask(task.value.taskNo)
    ElMessage.success('已暂停')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '暂停失败')
  }
}

async function onResume() {
  if (!task.value) return
  try {
    await resumeTask(task.value.taskNo)
    ElMessage.success('已恢复')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '恢复失败')
  }
}

async function onRetry() {
  if (!task.value) return
  try {
    await retryTask(task.value.taskNo)
    ElMessage.success('已重新入队')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '重试失败')
  }
}

/**
 * 手工合并：自动合并的门槛是项目开了 `allowMergeMain`，而人点这一下等于自己点头，
 * 所以这里不再看开关，但要让人清楚"这是把改动真的落进主分支"。
 */
const merging = ref(false)

async function onMerge() {
  if (!task.value) return
  // 失败任务的确认文案必须不一样：那时合进去的是"没过验收的那份改动"，
  // 和成功任务点这个按钮完全不是同一件事，用同一句话会让人以为是例行操作。
  const isFailed = task.value.status === 'FAILED'
  try {
    await ElMessageBox.confirm(
      isFailed
        ? '这个任务没有通过验收。它的改动会以快进合并的方式进到项目默认分支 —— 请先看过下面的 diff，确认这份改动本身可以接受。合并后主分支上的内容会变，确认继续？'
        : '把任务分支快进合并到项目默认分支。合并后主分支上的内容会变，确认继续？',
      isFailed ? '合并未验收的改动' : '合并回主分支',
      { type: 'warning' }
    )
  } catch {
    return
  }
  merging.value = true
  try {
    await mergeTask(task.value.taskNo)
    ElMessage.success('已合并')
    load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '合并失败')
  } finally {
    merging.value = false
  }
}

/**
 * 什么时候给人「现在合并」按钮。
 *
 * 原来是只对 SUCCESS 开放。实测 TASK-10135 才发现这等于把人堵死：那个任务
 * 改了 9 个文件、提交在任务分支上，但因为复核否决被判失败 —— 改动本身是好的
 * （和后来成功合并进 xiaoming 的 5a7ad415 内容完全一致），用户却在页面上
 * 既看不到改动、也没有任何合并入口，只能去命令行找 task/wx-2-1796… 这种名字。
 *
 * 所以失败任务也开放这个按钮，但含义变了：系统不自动合（没过验收的改动不该
 * 悄悄进你的分支），要不要合由人看完 diff 决定。这正是「危险动作要人点头」的用法。
 */
const canMergeManually = computed(() => {
  const t = task.value
  if (!t || !t.commitSha) return false
  if (t.status !== 'SUCCESS' && t.status !== 'FAILED') return false
  return t.mergeStatus !== 'MERGED'
})

function mergeLabel(s?: MergeStatus | null): string {
  switch (s) {
    case 'MERGED':
      return '已合并'
    case 'SKIPPED':
      return '未合并'
    case 'FAILED':
      return '合并失败'
    default:
      return '—'
  }
}

function mergeTone(s?: MergeStatus | null): string {
  switch (s) {
    case 'MERGED':
      return 'ok'
    case 'SKIPPED':
      return 'mute'
    case 'FAILED':
      return 'bad'
    default:
      return 'mute'
  }
}

let timer: number | undefined
onMounted(() => {
  load()
  // 任务在推进中就自动跟着刷，收尾后停。
  // 「待审批」也要刷：人可能在另一个标签页批了单，这里得跟着动起来，
  // 否则会一直停在"待审批"，看起来像批了没生效。
  timer = window.setInterval(() => {
    const s = task.value?.status
    if (s && (isActive(s) || s === 'WAITING_APPROVAL')) load()
  }, 5000)
})

onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
})
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* -------------------------------------------------------------- 待审批横幅 */
.wait {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  flex-wrap: wrap;
  padding: var(--space-3) var(--space-4);
  background: var(--warn-50, #fffbf0);
  border: 1px solid var(--warn-200, #f5d98b);
  border-left: 3px solid var(--warn-500, #e6a23c);
  border-radius: var(--radius);
}
.wait__main {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  flex-wrap: wrap;
}
.wait__main b {
  font-size: var(--text-md);
  color: var(--ink-900);
}
.wait__no {
  font-family: var(--font-mono);
  font-size: var(--text-sm);
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--bg-surface);
  border: 1px solid var(--warn-200, #f5d98b);
  color: var(--ink-700);
}
.wait__hint {
  flex: 1 1 320px;
  margin: 0;
  font-size: var(--text-sm);
  line-height: 1.7;
  color: var(--ink-500);
}

/* ------------------------------------------------------------------ 头部 */
.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
  padding: var(--space-3) var(--space-4);
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.head__line {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 5px;
}
.head__no {
  font-family: var(--font-mono);
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-700);
  letter-spacing: 0.01em;
}
.head__title {
  margin: 0;
  font-size: var(--text-lg);
  font-weight: 600;
  color: var(--ink-900);
  line-height: 1.4;
}
.head__act {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}

/* ------------------------------------------------------------------ 布局 */
.cols {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 320px;
  gap: var(--space-3);
  align-items: start;
}
.col {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  min-width: 0;
}

.panel {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4) var(--space-4);
}
.panel__head {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}
.panel__title {
  margin: 0;
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--ink-700);
  letter-spacing: 0.01em;
}
.panel__note {
  font-size: 10px;
  color: var(--ink-400);
}
.panel__act {
  margin-left: auto;
}

/* ------------------------------------------------------------------ 需求与决策 */
.quote {
  padding: var(--space-2) var(--space-3);
  border-left: 2px solid var(--brand-500);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: var(--bg-subtle);
  font-size: var(--text-xs);
  line-height: 1.8;
  color: var(--ink-800);
  white-space: pre-wrap;
  word-break: break-word;
}
.reason {
  margin: 0;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-600);
  white-space: pre-wrap;
  word-break: break-word;
}
.analysis {
  margin-top: var(--space-2);
  font-size: var(--text-xs);
  line-height: 1.7;
  color: var(--ink-700);
}
.analysis__lb {
  display: inline-block;
  margin-right: 6px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--ink-100);
  color: var(--ink-500);
  font-size: 10px;
}

/* ------------------------------------------------------------------ 步骤表 */
.num {
  font-variant-numeric: tabular-nums;
}
.dep {
  margin-left: 6px;
  font-size: 10px;
  color: var(--warning-dark);
}
.cell-note {
  color: var(--ink-500);
  font-size: 11px;
}
.dash {
  color: var(--ink-300);
}
.link {
  color: var(--brand-600);
  font-size: 11px;
}

/* ------------------------------------------------------------------ 验收 */
.gates {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  flex-wrap: wrap;
  padding: var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
}
.gate {
  display: flex;
  align-items: center;
  gap: 7px;
}
.gate__lb {
  font-size: 11px;
  color: var(--ink-400);
}
.gate__v {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--ink-700);
}

.notice {
  margin-top: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
  font-size: 11px;
  line-height: 1.7;
  color: var(--ink-600);
}
.notice--bad {
  background: var(--danger-bg);
  border-color: var(--border-danger);
  color: var(--danger-dark);
  white-space: pre-wrap;
  word-break: break-word;
}

.summary {
  margin-top: var(--space-3);
}
.summary__lb {
  font-size: 10px;
  color: var(--ink-400);
  margin-bottom: 4px;
}
.summary__text {
  margin: 0;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--success-bg);
  border: 1px solid var(--border-ok);
  font-size: var(--text-xs);
  line-height: 1.8;
  color: var(--ink-800);
  white-space: pre-wrap;
  word-break: break-word;
}

/* ------------------------------------------------------------------ 日志 */
.log {
  max-height: 460px;
  overflow: auto;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--term-bg);
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 1.8;
}
.log__empty {
  color: var(--term-dim);
  padding: var(--space-3) 0;
  text-align: center;
}
.log__line {
  display: flex;
  gap: var(--space-2);
}
.log__t {
  flex: 0 0 62px;
  color: var(--term-ok);
  font-variant-numeric: tabular-nums;
}
.log__k {
  flex: 0 0 72px;
  color: var(--term-line);
  text-transform: uppercase;
  font-size: 10px;
  padding-top: 2px;
}
.log__c {
  color: var(--term-fg);
  white-space: pre-wrap;
  word-break: break-word;
  min-width: 0;
}
.log__line.is-error .log__c {
  color: var(--term-err);
}
.log__line.is-warn .log__c {
  color: var(--term-warn);
}
.log__line.is-debug .log__c {
  color: var(--term-meta);
}

/* ------------------------------------------------------------------ 侧栏 */
.facts {
  margin: 0;
  display: grid;
  grid-template-columns: 74px minmax(0, 1fr);
  row-gap: 7px;
  column-gap: var(--space-2);
  font-size: 11px;
}
.facts dt {
  color: var(--ink-400);
}
.facts dd {
  margin: 0;
  color: var(--ink-800);
  word-break: break-word;
}
.path {
  font-family: var(--font-mono);
  font-size: 10px;
  color: var(--ink-600);
  word-break: break-all;
}

.agent {
  padding: var(--space-2) 0;
  border-bottom: 1px dashed var(--border);
}
.agent:last-child {
  border-bottom: none;
}
.agent__row {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.agent__name {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-800);
}
.agent__score {
  margin-left: auto;
  font-size: var(--text-xs);
  font-weight: 650;
  color: var(--brand-600);
  font-variant-numeric: tabular-nums;
}
.agent__score i {
  font-style: normal;
  font-size: 9px;
  font-weight: 400;
  color: var(--ink-400);
  margin-left: 1px;
}
.agent__detail {
  margin-top: 3px;
  font-size: 10px;
  line-height: 1.6;
  color: var(--ink-400);
  word-break: break-word;
}

/* ------------------------------------------------------------------ 小件 */
.pill {
  display: inline-block;
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--ink-100);
  color: var(--ink-600);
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
.pill--brand {
  background: var(--brand-50);
  color: var(--brand-700);
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}

.btn--danger {
  color: var(--danger-dark);
  border-color: var(--border-danger);
}
.btn--danger:hover {
  background: var(--danger-bg);
  color: var(--danger-dark);
  border-color: var(--danger);
}

.blank {
  padding: var(--space-5) 0;
  text-align: center;
  font-size: 11px;
  color: var(--ink-400);
}

@media (max-width: 1180px) {
  .cols {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
