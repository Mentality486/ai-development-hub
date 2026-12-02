<template>
  <div>
    <div class="bar">
      <div class="bar-left">
        <el-tag v-if="ov.configured" :type="statusType" effect="light" round>
          {{ statusLabel }}
        </el-tag>
        <span class="hint">
          {{ ov.configured ? ov.displayName : '未配置渠道' }}
        </span>
      </div>
      <div>
        <el-button size="small" :loading="checking" @click="onCheck">检查连接</el-button>
        <el-button size="small" type="primary" @click="load">刷新</el-button>
      </div>
    </div>

    <el-alert type="warning" :closable="false" show-icon style="margin-bottom: 16px">
      <template #title>关于「身份」：WeClaw 的 HTTP 模式不传发送者标识</template>
      <div class="alert-body">
        核实过源码（<code>agent/http_agent.go</code> 的 <code>Chat()</code>）：它只发
        <code>{"model", "messages"}</code>，本地的 conversationID 不会出现在请求体里。
        所以微信进来的消息拿不到"是谁发的"。单账号自用时按默认白名单用户处理，
        会话会被标记为 <b>INFERRED</b>（推断），而不是 <b>IDENTIFIED</b>（真拿到标识）。
        <br />
        详细核实过程与三种备选方案见 <code>docs/WeClaw协议核实报告.md</code>。
      </div>
    </el-alert>

    <div class="grid">
      <div class="card">
        <div class="card-hd">
          <span>网关连接</span>
          <el-tag v-if="ov.gatewayReachable" type="success" size="small" effect="plain">可达</el-tag>
          <el-tag v-else type="danger" size="small" effect="plain">不可达</el-tag>
        </div>
        <div class="card-bd">
          <div class="kv"><span>网关地址</span><code>{{ ov.gatewayUrl || '—' }}</code></div>
          <div class="kv">
            <span>连接详情</span>
            <span :class="ov.gatewayReachable ? 'ok' : 'bad'">{{ ov.gatewayDetail || '—' }}</span>
          </div>
          <div class="kv"><span>最近心跳</span><span>{{ ov.lastHeartbeatAt || '—' }}</span></div>
          <div v-if="ov.lastError" class="kv">
            <span>最近错误</span><span class="bad">{{ ov.lastError }}</span>
          </div>
          <div class="kv">
            <span>放行未知用户</span>
            <el-switch
              :model-value="!!ov.allowUnknown"
              size="small"
              @change="(v: boolean) => onToggleAllowUnknown(v)"
            />
          </div>
          <div class="tip">
            放行未知用户 = 任何能往这个微信号发消息的人都能指挥 Agent。
            默认关闭，开启前请确认这是你要的。
          </div>
        </div>
      </div>

      <div class="card">
        <div class="card-hd">
          <span>白名单（{{ ov.whitelistCount ?? 0 }} 人）</span>
          <el-button size="small" type="primary" link @click="userDlg = true">添加</el-button>
        </div>
        <div class="card-bd">
          <el-table :data="ov.whitelist || []" size="small" empty-text="还没有白名单成员">
            <el-table-column label="微信标识" min-width="180">
              <template #default="{ row }">
                <code>{{ row.externalUserId }}</code>
                <div v-if="row.displayName" class="tiny muted">{{ row.displayName }}</div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag :type="row.allowed ? 'success' : 'info'" size="small" effect="plain">
                  {{ row.allowed ? '允许' : '停用' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="130">
              <template #default="{ row }">
                <el-button link size="small" @click="onToggleUser(row)">
                  {{ row.allowed ? '停用' : '启用' }}
                </el-button>
                <el-button link type="danger" size="small" @click="onDeleteUser(row)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div class="tip">
            拿不到发送者标识时，系统取第一个「允许」的成员作为默认身份。
            单账号自用时通常只有一条，那就是你自己。
          </div>
        </div>
      </div>
    </div>

    <div class="card" style="margin-top: 16px">
      <div class="card-hd">
        <span>会话（{{ (ov.sessions || []).length }}）</span>
        <span class="tiny muted">点一行看消息回放</span>
      </div>
      <div class="card-bd">
        <el-table
          :data="ov.sessions || []"
          size="small"
          empty-text="还没有会话。微信发一条消息就会创建"
          @row-click="onOpenSession"
        >
          <el-table-column label="标题" min-width="140">
            <template #default="{ row }">{{ row.title || row.externalUserId }}</template>
          </el-table-column>
          <el-table-column label="身份来源" width="120">
            <template #default="{ row }">
              <el-tooltip
                :content="
                  row.identitySource === 'IDENTIFIED'
                    ? '请求里带了发送者标识，会话归属可信'
                    : 'HTTP 模式不带发送者标识，按默认白名单用户推断 —— 多人共用同一个微信号时会串上下文'
                "
              >
                <el-tag :type="row.identitySource === 'IDENTIFIED' ? 'success' : 'warning'" size="small" effect="plain">
                  {{ row.identitySource === 'IDENTIFIED' ? '已识别' : '推断' }}
                </el-tag>
              </el-tooltip>
            </template>
          </el-table-column>
          <el-table-column prop="messageCount" label="消息数" width="90" />
          <el-table-column label="最近消息" width="170">
            <template #default="{ row }">{{ row.lastMessageAt || '—' }}</template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <el-drawer v-model="msgDrawer" :title="`消息回放 · ${currentSession?.title || ''}`" size="640px">
      <div v-if="messages.length === 0" class="muted" style="padding: 20px; text-align: center">
        这个会话还没有消息
      </div>
      <div v-for="m in messages" :key="m.id" class="msg" :class="m.direction === 'IN' ? 'msg-in' : 'msg-out'">
        <div class="msg-hd">
          <span>{{ m.direction === 'IN' ? '用户' : '小明' }}</span>
          <span class="muted tiny">{{ m.createdAt }}</span>
          <el-tag
            v-if="m.direction === 'OUT' && m.sendStatus !== 'SENT'"
            :type="m.sendStatus === 'QUEUED' ? 'warning' : 'danger'"
            size="small"
            effect="plain"
          >
            {{ m.sendStatus === 'QUEUED' ? '待发箱' : '失败' }}
          </el-tag>
        </div>
        <div class="msg-body">{{ m.content }}</div>
        <div v-if="m.sendError" class="tiny bad">{{ m.sendError }}</div>
      </div>
    </el-drawer>

    <el-dialog v-model="userDlg" title="添加白名单成员" width="520px">
      <el-form label-width="110px">
        <el-form-item label="微信标识">
          <el-input v-model="userForm.externalUserId" placeholder="形如 wxid_xxx@im.wechat" />
        </el-form-item>
        <el-form-item label="备注名">
          <el-input v-model="userForm.displayName" placeholder="便于识别是谁，可空" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="userForm.note" type="textarea" :rows="2" placeholder="可空" />
        </el-form-item>
      </el-form>
      <div class="tip">
        HTTP 模式下系统拿不到发送者标识，所以这个标识目前主要用于「默认身份」与将来网关升级后使用。
        如果你只有一个微信号，填你自己的标识即可。
      </div>
      <template #footer>
        <el-button @click="userDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onAddUser">添加</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getChannelOverview, checkChannel, updateChannel, addWhitelist,
  setWhitelistAllowed, deleteWhitelist, listChannelMessages,
  type ChannelOverview, type ChannelSession, type ChannelUser, type ChannelMessage
} from '@/api/channel'

const ov = ref<ChannelOverview>({ configured: false })
const checking = ref(false)
const saving = ref(false)
const userDlg = ref(false)
const msgDrawer = ref(false)
const messages = ref<ChannelMessage[]>([])
const currentSession = ref<ChannelSession | null>(null)
const userForm = reactive({ externalUserId: '', displayName: '', note: '' })

const statusLabel = computed(() => {
  const s = ov.value.status
  return (
    { CONNECTED: '已连接', DISCONNECTED: '未连接', ERROR: '异常', DISABLED: '已停用' }[s || ''] ?? s ?? '未知'
  )
})
const statusType = computed(() => {
  const s = ov.value.status
  if (s === 'CONNECTED') return 'success'
  if (s === 'ERROR') return 'danger'
  return 'info'
})

async function load() {
  try {
    ov.value = await getChannelOverview()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onCheck() {
  checking.value = true
  try {
    const r = await checkChannel()
    if (r.reachable) {
      ElMessage.success(r.detail)
    } else {
      // 不可达是最常见的故障（WeClaw 没启动），把原因原样给出来
      ElMessage.warning(r.detail)
    }
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    checking.value = false
  }
}

async function onToggleAllowUnknown(v: boolean) {
  if (v) {
    try {
      await ElMessageBox.confirm(
        '开启后，任何能给这个微信号发消息的人都能指挥 Agent 执行任务。\n\n确认要开启吗？',
        '这是危险开关',
        { type: 'error', confirmButtonText: '仍然开启', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
  }
  try {
    await updateChannel({ allowUnknown: v ? 1 : 0 })
    ElMessage.success(v ? '已开启放行未知用户' : '已关闭放行未知用户')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onAddUser() {
  if (!userForm.externalUserId.trim()) {
    ElMessage.warning('微信标识不能为空')
    return
  }
  saving.value = true
  try {
    await addWhitelist({ ...userForm })
    ElMessage.success('已添加')
    userDlg.value = false
    userForm.externalUserId = ''
    userForm.displayName = ''
    userForm.note = ''
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function onToggleUser(row: ChannelUser) {
  try {
    await setWhitelistAllowed(row.id, !row.allowed)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onDeleteUser(row: ChannelUser) {
  try {
    await ElMessageBox.confirm(
      `把 ${row.externalUserId} 从白名单移除？\n\n移除后这个微信标识不能再指挥 Agent。`,
      '确认移除',
      { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteWhitelist(row.id)
    ElMessage.success('已移除')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onOpenSession(row: ChannelSession) {
  currentSession.value = row
  msgDrawer.value = true
  try {
    messages.value = await listChannelMessages(row.id)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

onMounted(load)
</script>

<style scoped>
.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 14px;
}
.bar-left {
  display: flex;
  align-items: center;
  gap: 10px;
}
.hint {
  color: #606266;
  font-size: 13px;
}
.grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}
.card {
  background: #fff;
  border-radius: 8px;
  border: 1px solid #ebeef5;
}
.card-hd {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 16px;
  border-bottom: 1px solid #f2f6fc;
  font-weight: 600;
  font-size: 14px;
}
.card-bd {
  padding: 14px 16px;
}
.kv {
  display: flex;
  gap: 10px;
  font-size: 13px;
  margin-bottom: 8px;
  align-items: center;
}
.kv > span:first-child {
  flex: 0 0 92px;
  color: #909399;
}
.ok {
  color: #67c23a;
}
.bad {
  color: #f56c6c;
}
.tip {
  margin-top: 10px;
  padding: 8px 10px;
  background: #fdf6ec;
  border-radius: 6px;
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
.alert-body {
  font-size: 12px;
  line-height: 1.8;
}
.tiny {
  font-size: 12px;
}
.muted {
  color: #909399;
}
.msg {
  margin-bottom: 14px;
  padding: 10px 12px;
  border-radius: 8px;
  max-width: 92%;
}
.msg-in {
  background: #f4f4f5;
}
.msg-out {
  background: #ecf5ff;
  margin-left: auto;
}
.msg-hd {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 6px;
  font-size: 12px;
  color: #909399;
}
.msg-body {
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
