<template>
  <div>
    <div class="bar">
      <div class="bar-left">
        <el-radio-group v-model="scope" size="small" @change="reload">
          <el-radio-button value="">全部 {{ list?.total ?? 0 }}</el-radio-button>
          <el-radio-button v-for="s in scopes" :key="s" :value="s">
            {{ label(s) }} {{ list?.distribution?.[s] ?? 0 }}
          </el-radio-button>
        </el-radio-group>
      </div>
      <div class="bar-right">
        <el-input
          v-model="keyword"
          placeholder="搜标题或内容"
          clearable
          size="small"
          style="width: 200px"
          @keyup.enter="reload"
          @clear="reload"
        />
        <el-select v-model="status" size="small" style="width: 110px" @change="reload">
          <el-option label="生效中" value="ACTIVE" />
          <el-option label="已归档" value="ARCHIVED" />
          <el-option label="全部" value="" />
        </el-select>
        <el-button size="small" @click="openPreview">AI 会看到什么</el-button>
        <el-button size="small" @click="onExport">导出 .md</el-button>
        <el-button type="primary" size="small" @click="openCreate">记一条</el-button>
      </div>
    </div>

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px">
      记忆是分层的：系统层对所有对话生效，用户/项目/Agent 层按当前上下文召回。
      <b>每次对话每层只带 8 条、总篇幅不超过 3000 字</b>，所以不是记得越多越好 ——
      点「AI 会看到什么」能看清它实际拿到了哪些。
    </el-alert>

    <div v-loading="loading">
      <el-empty v-if="!loading && !items.length" description="还没有记忆。点右上角「记一条」开始" />

      <div v-for="m in items" :key="m.id" class="mcard" :class="{ archived: m.status === 'ARCHIVED' }">
        <div class="mc-head">
          <div class="mc-title">
            <el-tag size="small" effect="plain">{{ label(m.scope) }}</el-tag>
            <code v-if="m.scopeKey && m.scopeKey !== 'global'" class="scope-key">{{ m.scopeKey }}</code>
            <span class="title-text">{{ m.title }}</span>
          </div>
          <div class="mc-actions">
            <span class="importance" :title="`重要度 ${m.importance}/5`">
              <span v-for="i in 5" :key="i" class="dot" :class="{ on: i <= m.importance }"></span>
            </span>
            <el-button link size="small" @click="openEdit(m)">编辑</el-button>
            <el-button v-if="m.status === 'ACTIVE'" link size="small" @click="onArchive(m)">归档</el-button>
            <el-button v-else link size="small" type="primary" @click="onRestore(m)">恢复</el-button>
            <el-button link size="small" type="danger" @click="onDelete(m)">删除</el-button>
          </div>
        </div>

        <div class="mc-body">{{ m.content }}</div>

        <div class="mc-foot">
          <span class="src">{{ sourceLabel(m.source) }}</span>
          <span v-if="m.tags" class="tags">{{ m.tags }}</span>
          <span class="hit">被用到 {{ m.hitCount }} 次</span>
          <span class="time">{{ fmt(m.updatedAt) }}</span>
        </div>
      </div>

      <el-pagination
        v-if="list && list.total > (list.size || 20)"
        v-model:current-page="page"
        :page-size="list.size"
        :total="list.total"
        layout="prev, pager, next, total"
        style="margin-top: 16px; justify-content: flex-end"
        @current-change="reload"
      />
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
        <el-input v-model="previewForm.userKey" size="small" placeholder="用户标识，如 wangchong@im.wechat" style="width: 220px" />
        <el-input v-model="previewForm.projectId" size="small" placeholder="项目 ID，可空" style="width: 120px" />
        <el-input v-model="previewForm.agentKey" size="small" placeholder="Agent，如 claude" style="width: 140px" />
        <el-button size="small" type="primary" @click="loadPreview">预览</el-button>
      </div>

      <div v-if="preview" class="preview-meta">
        共 <b>{{ preview.chars }}</b> 字
        <el-tag v-if="preview.empty" size="small" type="info" style="margin-left: 8px">没有命中任何记忆</el-tag>
        <el-tag v-else size="small" type="success" style="margin-left: 8px">会拼进系统提示词</el-tag>
      </div>

      <pre v-if="preview && !preview.empty" class="preview-body">{{ preview.text }}</pre>
      <el-empty v-else-if="preview" description="当前上下文没有可用记忆" />
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listMemories, createMemory, updateMemory, archiveMemory, restoreMemory, deleteMemory,
  previewRecall, MEMORY_EXPORT_URL,
  type Memory, type MemoryListResult, type MemoryPayload, type MemoryScope,
  type MemoryStatus, type RecallPreview
} from '@/api/memory'

const scopes: MemoryScope[] = ['SYSTEM', 'USER', 'PROJECT', 'AGENT', 'TASK']
const ALLOWED_SCOPE_KEYS: Record<MemoryScope, string> = {
  SYSTEM: '只有 global',
  USER: '填用户标识（微信里看到的那串，如 wangchong@im.wechat）',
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
const items = computed(() => list.value?.items ?? [])

const SRC_LABEL: Record<string, string> = {
  MANUAL: '人工录入',
  AGENT: 'Agent 写的',
  CHANNEL: '对话里说的',
  IMPORT: '导入'
}

function label(s: string) {
  return list.value?.scopeLabels?.[s] ?? s
}

function sourceLabel(s: string) {
  return SRC_LABEL[s] ?? s
}

function fmt(t: string | null) {
  if (!t) return ''
  return t.replace('T', ' ').slice(0, 16)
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
.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}
.bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.bar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mcard {
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  padding: 14px 16px;
  margin-bottom: 12px;
  background: var(--bg-surface);
}
.mcard.archived {
  opacity: 0.62;
  background: var(--el-fill-color-lighter);
}
.mc-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.mc-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}
.scope-key {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-light);
  padding: 1px 6px;
  border-radius: 4px;
}
.title-text {
  font-weight: 600;
  font-size: 14px;
}
.mc-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.importance {
  display: inline-flex;
  gap: 2px;
  margin-right: 8px;
}
.importance .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--el-border-color);
}
.importance .dot.on {
  background: var(--el-color-warning);
}
.mc-body {
  margin: 10px 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--el-text-color-regular);
  white-space: pre-wrap;
  word-break: break-word;
}
.mc-foot {
  display: flex;
  gap: 14px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  flex-wrap: wrap;
}
.form-tip {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
  margin-top: 4px;
}
.preview-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.preview-meta {
  font-size: 13px;
  color: var(--el-text-color-regular);
  margin-bottom: 10px;
}
.preview-body {
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-light);
  border-radius: 6px;
  padding: 14px;
  font-size: 12px;
  line-height: 1.75;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 60vh;
  overflow: auto;
}
</style>
