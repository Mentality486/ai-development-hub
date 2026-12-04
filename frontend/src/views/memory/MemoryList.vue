<template>
  <div class="page">
    <!--
      工具条：作用域切换是这个页面的主筛选，做成 chip 而不是 el-radio-group ——
      EP 的单选组会带上整组描边和深色选中块，一屏里它比记忆卡本身还抢眼。
      数量直接写在 chip 上，不用再让人点开每个作用域数一遍。
    -->
    <div class="toolbar">
      <div class="toolbar__left">
        <button class="chip" :class="{ 'is-active': scope === '' }" @click="setScope('')">
          全部 <b class="n">{{ list?.total ?? 0 }}</b>
        </button>
        <button
          v-for="s in scopes"
          :key="s"
          class="chip"
          :class="{ 'is-active': scope === s }"
          @click="setScope(s)"
        >
          {{ label(s) }} <b class="n">{{ list?.distribution?.[s] ?? 0 }}</b>
        </button>
      </div>
      <div class="toolbar__right">
        <el-button size="small" text @click="helpOpen = !helpOpen">
          {{ helpOpen ? '收起说明' : '这是什么' }}
        </el-button>
        <el-button size="small" @click="openPreview">AI 会看到什么</el-button>
        <el-button size="small" @click="onExport">导出 .md</el-button>
        <el-button size="small" type="primary" @click="openCreate">记一条</el-button>
      </div>
    </div>

    <div v-if="helpOpen" class="help">
      记忆是分层的：系统层对所有对话生效，用户 / 项目 / Agent 层按当前上下文召回。
      <b>每次对话每层只带 8 条、总篇幅不超过 3000 字</b>，所以不是记得越多越好 ——
      点「AI 会看到什么」能看清它这一次实际拿到了哪几条。
    </div>

    <div class="toolbar toolbar--sub">
      <el-input
        v-model="keyword"
        placeholder="搜标题或内容"
        clearable
        size="small"
        class="search"
        @keyup.enter="reload"
        @clear="reload"
      >
        <template #prefix><el-icon><Search /></el-icon></template>
      </el-input>
      <el-select v-model="status" size="small" style="width: 108px" @change="reload">
        <el-option label="生效中" value="ACTIVE" />
        <el-option label="已归档" value="ARCHIVED" />
        <el-option label="全部" value="" />
      </el-select>
      <span class="count" v-if="list">{{ list.total }} 条</span>
    </div>

    <div v-loading="loading">
      <!-- 空状态自绘：el-empty 的大图在列表页一屏最多放 4 张卡的位置太占地方 -->
      <div v-if="!loading && !items.length" class="blank">
        <div class="blank__mark">✦</div>
        <div class="blank__title">还没有记忆</div>
        <div class="blank__desc">
          记忆是给 AI 的长期上下文 —— 放那些「说过一次就不想再说第二次」的事。
        </div>
        <el-button size="small" type="primary" @click="openCreate">记第一条</el-button>
      </div>

      <article v-for="m in items" :key="m.id" class="memo" :class="{ 'is-archived': m.status === 'ARCHIVED' }">
        <header class="memo__head">
          <div class="memo__scope">
            <span class="tag" :class="'tag--' + m.scope.toLowerCase()">{{ label(m.scope) }}</span>
            <code v-if="m.scopeKey && m.scopeKey !== 'global'" class="mono">{{ m.scopeKey }}</code>
            <span v-if="m.status === 'ARCHIVED'" class="tag tag--off">已归档</span>
          </div>
          <div class="memo__right">
            <span class="imp" :title="`重要度 ${m.importance}/5`">
              <span v-for="i in 5" :key="i" class="imp__dot" :class="{ on: i <= m.importance }"></span>
            </span>
            <el-dropdown trigger="click" @command="(c: string) => onMore(c, m)">
              <button class="more" aria-label="更多操作">···</button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="edit">编辑</el-dropdown-item>
                  <el-dropdown-item v-if="m.status === 'ACTIVE'" command="archive">归档</el-dropdown-item>
                  <el-dropdown-item v-else command="restore">恢复</el-dropdown-item>
                  <el-dropdown-item command="delete" divided>删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </header>

        <!--
          标题与正文重复时不显示标题。
          自动沉淀出来的记忆标题就是正文前 40 字（见 MemoryWriterImpl），
          原样渲染会出现「同一句话说两遍、第二遍还被截断」，看着像数据存重了。
        -->
        <h3 v-if="!titleIsBody(m)" class="memo__title">{{ m.title }}</h3>

        <!-- 内容默认折两行：一屏要能扫到更多条；需要细看时展开 -->
        <div class="memo__body" :class="{ 'is-open': expanded.has(m.id) }">{{ m.content }}</div>
        <button v-if="needsToggle(m.content)" class="memo__toggle" @click="toggle(m.id)">
          {{ expanded.has(m.id) ? '收起' : '展开全文' }}
        </button>

        <footer class="memo__foot">
          <span>{{ sourceLabel(m.source) }}</span>
          <span v-if="m.tags" class="tags">{{ m.tags }}</span>
          <span class="hit" :class="{ 'is-zero': !m.hitCount }">被用到 {{ m.hitCount }} 次</span>
          <span class="time">{{ fmtTime(m.updatedAt) }}</span>
        </footer>
      </article>

      <div class="pager" v-if="list && list.total > (list.size || 20)">
        <el-pagination
          v-model:current-page="page"
          :page-size="list.size"
          :total="list.total"
          layout="prev, pager, next"
          background
          small
          @current-change="reload"
        />
      </div>
    </div>

    <el-drawer v-model="editVisible" :title="editing ? '编辑记忆' : '记一条记忆'" size="560px">
      <el-form :model="form" label-width="88px">
        <el-form-item label="作用域">
          <el-select v-model="form.scope" style="width: 100%" :disabled="!!editing" @change="onScopeChange">
            <el-option v-for="s in scopes" :key="s" :label="label(s)" :value="s" />
          </el-select>
          <div class="form-tip">{{ scopeHint(form.scope) }}</div>
        </el-form-item>
        <el-form-item v-if="form.scope !== 'SYSTEM'" label="作用对象">
          <el-input v-model="form.scopeKey" :placeholder="scopeKeyPlaceholder(form.scope)" />
          <div class="form-tip">{{ scopeKeyHint(form.scope) }}</div>
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="form.title" placeholder="一句话概括这条记忆" maxlength="200" show-word-limit />
        </el-form-item>
        <el-form-item label="内容">
          <el-input
            v-model="form.content"
            type="textarea"
            :rows="8"
            placeholder="写清结论和缘由。AI 每次只看到摘要式的几行，越具体越有用"
          />
        </el-form-item>
        <el-form-item label="重要度">
          <el-rate v-model="form.importance" :max="5" show-score score-template="{value} / 5" />
          <div class="form-tip">召回时按重要度排序，5 分的会优先占篇幅</div>
        </el-form-item>
        <el-form-item label="标签">
          <el-input v-model="form.tags" placeholder="逗号分隔，可选" />
        </el-form-item>
      </el-form>

      <el-alert type="warning" :closable="false" show-icon style="margin-bottom: 12px">
        密码、Token、API Key 一律不要写进记忆 —— 后端会拦下并告诉你命中了哪类凭据。
        凭据请放 <code>deploy/.env</code>。
      </el-alert>

      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSave">保存</el-button>
      </template>
    </el-drawer>

    <el-drawer v-model="previewVisible" title="AI 实际会看到的记忆" size="620px">
      <div class="preview-bar">
        <el-input v-model="previewForm.userKey" size="small" placeholder="登录名，如 admin" style="width: 220px" />
        <el-input v-model="previewForm.projectId" size="small" placeholder="项目 ID，可空" style="width: 120px" />
        <el-input v-model="previewForm.agentKey" size="small" placeholder="Agent，如 claude" style="width: 140px" />
        <el-button size="small" type="primary" @click="loadPreview">预览</el-button>
      </div>

      <div v-if="preview" class="preview-meta">
        共 <b>{{ preview.chars }}</b> 字
        <span v-if="preview.empty" class="tag tag--off" style="margin-left: 8px">没有命中任何记忆</span>
        <span v-else class="tag tag--on" style="margin-left: 8px">会拼进系统提示词</span>
      </div>

      <pre v-if="preview && !preview.empty" class="preview-body">{{ preview.text }}</pre>
      <div v-else-if="preview" class="blank">
        <div class="blank__mark">✦</div>
        <div class="blank__title">当前上下文没有可用记忆</div>
        <div class="blank__desc">
          系统级、这个账号、以及当前项目三层都没有命中 —— {{ auth.aiLabel }}这次只会按人格和规则回答。
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import {
  listMemories, createMemory, updateMemory, archiveMemory, restoreMemory, deleteMemory,
  previewRecall, MEMORY_EXPORT_URL,
  type Memory, type MemoryListResult, type MemoryPayload, type MemoryScope,
  type MemoryStatus, type RecallPreview
} from '@/api/memory'
import { fmtTime } from '@/utils/time'
import { useAuthStore } from '@/stores/auth'

// 空态文案里那句"谁只会按人格回答"，名字得跟着当前账号走。
const auth = useAuthStore()

const scopes: MemoryScope[] = ['SYSTEM', 'USER', 'PROJECT', 'AGENT', 'TASK']
// USER 层这里以前写的是「填微信里看到的那串，如 wangchong@im.wechat」——
// 那是后端还没统一 key 之前的说法。现在网页端和微信端都用登录名，
// 同一个人只该有一份记忆；提示不改的话，用户照着填微信标识，
// 那条记忆在他自己网页对话里永远召不回来，而且不报错。
const ALLOWED_SCOPE_KEYS: Record<MemoryScope, string> = {
  SYSTEM: '只有 global',
  USER: '填登录名（如 admin）',
  PROJECT: '填项目编号，如 MG-PMS',
  AGENT: '填 Agent 标识，如 claude / codex / opencode',
  TASK: '填任务编号，如 TASK-10001'
}

const list = ref<MemoryListResult | null>(null)
const loading = ref(false)
const keyword = ref('')
const scope = ref<MemoryScope | ''>('')
const status = ref<MemoryStatus | ''>('ACTIVE')
const page = ref(1)
const helpOpen = ref(false)
const items = computed(() => list.value?.items ?? [])

/** 展开过全文的条目。用 Set 而不是每条一个 ref，列表刷新后自动失效。 */
const expanded = ref(new Set<number>())
function toggle(id: number) {
  const s = expanded.value
  if (s.has(id)) s.delete(id)
  else s.add(id)
  // Set 的增删不会触发响应式（Vue 会代理 Set，这里显式重建一次更稳）
  expanded.value = new Set(s)
}
/** 折叠两行能装下的大概 120 字，超过才给展开按钮。 */
function needsToggle(content: string) {
  return (content?.length ?? 0) > 120
}

/**
 * 标题是否只是正文的截断。
 *
 * <p>自动沉淀的记忆标题取正文前 40 字，和正文是同一句话。卡片上先显示一行标题、
 * 紧接着又显示同样的正文（还可能被折成两行截断），读起来像同一条存了两遍。
 * 这种情况直接省掉标题那一行，正文本身已经说清楚了。
 */
function titleIsBody(m: { title: string; content: string }) {
  const t = (m.title ?? '').trim()
  const c = (m.content ?? '').trim()
  if (!t || !c) return false
  // 正文就是标题本身，或者正文以标题开头（截断成 40 字的情形）
  return c === t || c.startsWith(t) || t.startsWith(c)
}

function setScope(s: MemoryScope | '') {
  if (scope.value === s) return
  scope.value = s
  page.value = 1
  void reload()
}

const SRC_LABEL: Record<string, string> = {
  MANUAL: '人工录入',
  AGENT: 'Agent 写的',
  CHANNEL: '对话里说的',
  IMPORT: '导入',
  // 与上面几种分开标：这类是模型自己判断"以后用得上"存下的，不是用户明确要求记的。
  // 看到一条不对的记忆时，能一眼分辨这是 AI 自己猜的还是人交代的。
  AUTO: 'AI 自己记的'
}

function label(s: string) {
  return list.value?.scopeLabels?.[s] ?? s
}

function sourceLabel(s: string) {
  return SRC_LABEL[s] ?? s
}

function scopeHint(s: MemoryScope) {
  return {
    SYSTEM: '所有对话都会带上，放全局规则和常识',
    USER: '只在这个人的对话里带上',
    PROJECT: '只在这个项目的任务里带上',
    AGENT: '只在这个 Agent 执行时带上',
    TASK: '只在这条任务里带上'
  }[s]
}

function scopeKeyPlaceholder(s: MemoryScope) {
  return s === 'SYSTEM' ? 'global' : ALLOWED_SCOPE_KEYS[s]
}

function scopeKeyHint(s: MemoryScope) {
  return ALLOWED_SCOPE_KEYS[s]
}

async function reload() {
  loading.value = true
  try {
    list.value = await listMemories({
      scope: scope.value || undefined,
      status: status.value || undefined,
      keyword: keyword.value || undefined,
      page: page.value,
      size: 20
    })
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

const editVisible = ref(false)
const saving = ref(false)
const editing = ref<Memory | null>(null)
const form = reactive<MemoryPayload>({
  scope: 'SYSTEM',
  scopeKey: 'global',
  title: '',
  content: '',
  tags: '',
  importance: 3
})

function resetForm() {
  form.scope = 'SYSTEM'
  form.scopeKey = 'global'
  form.title = ''
  form.content = ''
  form.tags = ''
  form.importance = 3
}

function onScopeChange() {
  form.scopeKey = form.scope === 'SYSTEM' ? 'global' : ''
}

function openCreate() {
  editing.value = null
  resetForm()
  editVisible.value = true
}

function openEdit(m: Memory) {
  editing.value = m
  form.scope = m.scope
  form.scopeKey = m.scopeKey
  form.title = m.title
  form.content = m.content
  form.tags = m.tags ?? ''
  form.importance = m.importance
  editVisible.value = true
}

async function onSave() {
  if (!form.title.trim()) {
    ElMessage.warning('标题不能为空')
    return
  }
  if (!form.content.trim()) {
    ElMessage.warning('内容不能为空')
    return
  }
  // 用户层留空在后端会被拒（scope_key='' 会被召回进所有人的提示词），
  // 与其等一个往返，不如在这里先说清楚。
  if (form.scope === 'USER' && !(form.scopeKey ?? '').trim()) {
    ElMessage.warning('用户记忆要填登录名；想让所有人都看到请把层级改成「系统」')
    return
  }
  saving.value = true
  try {
    const body: MemoryPayload = {
      ...form,
      scopeKey: form.scope === 'SYSTEM' ? 'global' : form.scopeKey
    }
    if (editing.value) {
      await updateMemory(editing.value.id, body)
      ElMessage.success('已保存')
    } else {
      await createMemory(body)
      ElMessage.success('已记住')
    }
    editVisible.value = false
    await reload()
  } catch (e) {
    // 后端会把「命中了哪类凭据」直接回来说，原样展示即可
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

/** 四个操作收进一个「···」：一行放四个文字按钮会把标题挤成两行。 */
function onMore(cmd: string, m: Memory) {
  if (cmd === 'edit') openEdit(m)
  else if (cmd === 'archive') void onArchive(m)
  else if (cmd === 'restore') void onRestore(m)
  else if (cmd === 'delete') void onDelete(m)
}

async function onArchive(m: Memory) {
  try {
    await archiveMemory(m.id)
    ElMessage.success('已归档，可随时恢复')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onRestore(m: Memory) {
  try {
    await restoreMemory(m.id)
    ElMessage.success('已恢复')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onDelete(m: Memory) {
  try {
    await ElMessageBox.confirm(
      `「${m.title}」将被彻底删除，无法找回。如果只是暂时不想用，建议归档。`,
      '确认删除',
      { type: 'warning', confirmButtonText: '彻底删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteMemory(m.id)
    ElMessage.success('已删除')
    await reload()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

const previewVisible = ref(false)
const preview = ref<RecallPreview | null>(null)
const previewForm = reactive({ userKey: '', projectId: '', agentKey: '' })

function openPreview() {
  preview.value = null
  previewVisible.value = true
}

async function loadPreview() {
  try {
    preview.value = await previewRecall({
      userKey: previewForm.userKey || undefined,
      projectId: previewForm.projectId ? Number(previewForm.projectId) : undefined,
      agentKey: previewForm.agentKey || undefined
    })
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

function onExport() {
  // 直接跳转下载：axios 拿不到浏览器下载行为，还要自己造 blob
  window.open(MEMORY_EXPORT_URL, '_blank')
}

onMounted(reload)
</script>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 工具条 */
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}
.toolbar--sub {
  justify-content: flex-start;
  padding-bottom: var(--space-1);
}
.toolbar__left {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.toolbar__right {
  display: flex;
  align-items: center;
  gap: var(--space-1);
}
.search {
  width: 220px;
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 11px;
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
  background: var(--bg-surface);
  color: var(--ink-600);
  font-size: var(--text-sm);
  font-family: inherit;
  cursor: pointer;
  transition: all 0.16s ease;
}
.chip:hover {
  border-color: var(--border-strong);
  color: var(--ink-900);
}
.chip.is-active {
  background: var(--brand-50);
  border-color: var(--brand-200);
  color: var(--brand-600);
  font-weight: 600;
}
/* 数量用弱一点的样式：作用是「知道有几条」，不是被读的数字 */
.chip .n {
  font-variant-numeric: tabular-nums;
  font-weight: 500;
  font-size: 11px;
  color: var(--ink-400);
}
.chip.is-active .n {
  color: var(--brand-500);
}

.count {
  font-size: var(--text-xs);
  color: var(--ink-400);
}

.help {
  padding: var(--space-3) var(--space-4);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  font-size: var(--text-sm);
  line-height: 1.8;
  color: var(--ink-600);
}

/* ------------------------------------------------------------------ 空状态 */
.blank {
  padding: var(--space-10) var(--space-4);
  text-align: center;
}
.blank__mark {
  width: 42px;
  height: 42px;
  margin: 0 auto var(--space-3);
  border-radius: var(--radius-full);
  background: var(--brand-50);
  color: var(--brand-500);
  font-size: 18px;
  line-height: 42px;
}
.blank__title {
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.blank__desc {
  margin: 4px auto var(--space-4);
  max-width: 380px;
  font-size: var(--text-sm);
  color: var(--ink-500);
  line-height: 1.7;
}

/* ------------------------------------------------------------------ 记忆卡 */
.memo {
  background: var(--bg-surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-3) var(--space-4);
  margin-bottom: var(--space-2);
  transition: border-color 0.16s ease;
}
.memo:hover {
  border-color: var(--border-strong);
}
.memo.is-archived {
  background: var(--ink-50);
}
.memo.is-archived .memo__title,
.memo.is-archived .memo__body {
  color: var(--ink-500);
}

.memo__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.memo__scope {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.memo__right {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex: none;
}

.tag {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: var(--radius-full);
  background: var(--ink-100);
  color: var(--ink-600);
}
/* 五个作用域各给一个低饱和度色：扫列表时靠颜色认层，不用读字 */
.tag--system {
  background: var(--brand-50);
  color: var(--brand-600);
}
.tag--user {
  background: var(--success-bg);
  color: var(--success-dark);
}
.tag--project {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.tag--agent {
  background: var(--brand-50);
  color: var(--brand-700);
}
.tag--task {
  background: var(--ink-100);
  color: var(--ink-600);
}
.tag--off {
  background: var(--ink-100);
  color: var(--ink-400);
}
.tag--on {
  background: var(--success-bg);
  color: var(--success-dark);
}

.imp {
  display: inline-flex;
  gap: 2px;
}
.imp__dot {
  width: 5px;
  height: 5px;
  border-radius: var(--radius-full);
  background: var(--ink-200);
}
.imp__dot.on {
  background: var(--warning);
}

.more {
  border: none;
  background: none;
  color: var(--ink-400);
  font-size: 15px;
  line-height: 1;
  padding: 2px 6px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  letter-spacing: 1px;
}
.more:hover {
  background: var(--bg-hover);
  color: var(--ink-700);
}

.memo__title {
  margin: var(--space-2) 0 0;
  font-size: var(--text-base);
  font-weight: 600;
  color: var(--ink-900);
  line-height: 1.5;
}

.memo__body {
  margin-top: 6px;
  font-size: var(--text-sm);
  line-height: 1.75;
  color: var(--ink-700);
  white-space: pre-wrap;
  word-break: break-word;
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
  overflow: hidden;
}
.memo__body.is-open {
  display: block;
  -webkit-line-clamp: unset;
  overflow: visible;
}
.memo__toggle {
  margin-top: 4px;
  border: none;
  background: none;
  padding: 0;
  color: var(--brand-500);
  font-size: var(--text-xs);
  font-family: inherit;
  cursor: pointer;
}
.memo__toggle:hover {
  text-decoration: underline;
}

.memo__foot {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
  margin-top: var(--space-3);
  padding-top: var(--space-2);
  border-top: 1px solid var(--border);
  font-size: var(--text-xs);
  color: var(--ink-400);
}
.memo__foot .tags {
  color: var(--ink-500);
}
.memo__foot .hit.is-zero {
  color: var(--ink-300);
}
.memo__foot .time {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--space-4);
}

/* ------------------------------------------------------------------ 抽屉 */
.form-tip {
  font-size: var(--text-xs);
  color: var(--ink-500);
  line-height: 1.6;
  margin-top: 4px;
}
.preview-bar {
  display: flex;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  flex-wrap: wrap;
}
.preview-meta {
  font-size: var(--text-sm);
  color: var(--ink-700);
  margin-bottom: var(--space-2);
  display: flex;
  align-items: center;
}
.preview-body {
  background: var(--ink-50);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: var(--space-3);
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-700);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 60vh;
  overflow: auto;
  margin: 0;
}
</style>
