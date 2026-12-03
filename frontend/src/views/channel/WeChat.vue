<template>
  <div>
    <!-- 微信号列表：一个号 = 一条渠道。多个号时靠它区分「登录到哪一个」 -->
    <div class="card" style="margin-bottom: 16px">
      <div class="card-hd">
        <span>微信号（{{ channels.length }}）</span>
        <el-button size="small" type="primary" link @click="openChannelDlg">加一个号</el-button>
      </div>
      <div class="card-bd">
        <el-table
          :data="channels"
          size="small"
          empty-text="还没有微信号"
          highlight-current-row
          :current-row-key="currentKey"
          row-key="channelKey"
          @current-change="onPickChannel"
        >
          <el-table-column label="名称" min-width="150">
            <template #default="{ row }">
              <b>{{ row.displayName || row.channelKey }}</b>
              <el-tag v-if="row.isDefault" size="small" effect="plain" style="margin-left: 6px">默认</el-tag>
              <div class="tiny muted">{{ row.channelKey }}</div>
            </template>
          </el-table-column>
          <el-table-column label="登录状态" width="170">
            <template #default="{ row }">
              <el-tag v-if="row.loggedIn" type="success" size="small" effect="plain">已登录</el-tag>
              <el-tag v-else type="info" size="small" effect="plain">未登录</el-tag>
              <div v-if="row.botId" class="tiny muted">{{ row.botId }}</div>
            </template>
          </el-table-column>
          <el-table-column label="归属账号" width="130">
            <template #default="{ row }">
              <!-- 归属人决定「这个号收到的消息默认用谁的 AI 总管」 -->
              <el-tag v-if="row.ownerUserId" size="small" effect="plain">
                {{ userName(row.ownerUserId) }}
              </el-tag>
              <span v-else class="tiny muted">无主（用兜底）</span>
            </template>
          </el-table-column>
          <el-table-column label="白名单" width="80">
            <template #default="{ row }">
              <span>{{ row.whitelistCount }} 人</span>
            </template>
          </el-table-column>
          <el-table-column label="最近拉取" width="170">
            <template #default="{ row }">
              <span class="tiny">{{ row.lastPollAt || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="150">
            <template #default="{ row }">
              <el-button link size="small" @click.stop="openOwnerDlg(row)">改归属</el-button>
              <el-button link size="small" @click.stop="onToggleChannel(row)">
                {{ row.enabled ? '停用' : '启用' }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="tip">
          点一行切换到那个号 —— 下面的登录、白名单、会话都只针对<b>当前选中的号</b>。
          多个号各自独立扫码、各自一条轮询线程，互不影响。
        </div>
      </div>
    </div>

    <!-- 扫码登录：自研 iLink 通道，不需要装任何外部软件 -->
    <div class="card" style="margin-bottom: 16px">
      <div class="card-hd">
        <span>微信登录</span>
        <div>
          <el-tag v-if="currentChannel" size="small" effect="plain" style="margin-right: 6px">
            {{ currentChannel.displayName || currentChannel.channelKey }}
          </el-tag>
          <el-tag v-if="login.loggedIn" type="success" size="small" effect="plain">已登录</el-tag>
          <el-tag v-else type="info" size="small" effect="plain">未登录</el-tag>
          <el-tag
            :type="poller.running ? 'success' : 'info'"
            size="small"
            effect="plain"
            style="margin-left: 6px"
          >
            轮询{{ poller.running ? '运行中' : '已停止' }}
          </el-tag>
        </div>
      </div>
      <div class="card-bd">
        <div v-if="login.loggedIn" class="login-row">
          <div class="login-info">
            <div class="kv"><span>机器人 ID</span><code>{{ login.botId || '—' }}</code></div>
            <div class="kv"><span>接口基址</span><code>{{ login.baseUrl || '默认' }}</code></div>
            <div class="kv">
              <span>最近拉取</span><span>{{ login.lastPollAt || '—' }}</span>
            </div>
            <div v-if="login.lastError" class="kv">
              <span>最近错误</span><span class="bad">{{ login.lastError }}</span>
            </div>
          </div>
          <div class="login-actions">
            <el-button size="small" @click="onTogglePoller">
              {{ poller.running ? '暂停轮询' : '启动轮询' }}
            </el-button>
            <el-button size="small" type="danger" plain @click="onLogout">退出登录</el-button>
          </div>
        </div>

        <div v-else class="login-row">
          <div class="login-info">
            <div v-if="!qrcode">
              <p class="muted">
                点「扫码登录」后，用微信扫描弹出的二维码即可接入。
                <b>不需要安装 Go、不需要编译任何程序</b> —— 协议已内置在系统里。
              </p>
            </div>
            <div v-else class="qr-wrap">
              <img v-if="qrImageSrc" :src="qrImageSrc" alt="微信登录二维码" class="qr" />
              <div v-else class="qr-fallback">
                <p class="muted">
                  二维码图片生成失败，请用手机浏览器打开下面的链接完成扫码：
                </p>
                <code class="qr-code">{{ qrContent || qrcode }}</code>
              </div>
              <div class="qr-state">
                <el-tag :type="qrTagType" size="small">{{ qrLabel }}</el-tag>
                <span v-if="qrError" class="tiny bad">{{ qrError }}</span>
              </div>
            </div>
          </div>
          <div class="login-actions">
            <el-button
              size="small"
              type="primary"
              :loading="loginStarting"
              @click="onStartLogin"
            >
              {{ qrcode ? '重新获取' : '扫码登录' }}
            </el-button>
          </div>
        </div>
      </div>
    </div>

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

    <el-alert type="info" :closable="false" show-icon style="margin-bottom: 16px">
      <template #title>身份来源：现在能拿到真正的发送者标识了</template>
      <div class="alert-body">
        自研通道直连微信 iLink 协议，<code>getupdates</code> 的响应里带
        <code>from_user_id</code>，所以会话会标为 <b>IDENTIFIED</b>（真拿到标识），
        不同的人不会串上下文。
        <br />
        只有在用旧的 WeClaw HTTP 网关模式时，才会退化成 <b>INFERRED</b>（按默认用户推断）——
        那种模式下它只发 <code>{"model", "messages"}</code>，不传发送者。
        核实过程见 <code>docs/WeClaw协议核实报告.md</code>，自研实现见
        <code>docs/自研微信接入说明.md</code>。
      </div>
    </el-alert>

    <div class="grid">
      <div class="card">
        <div class="card-hd">
          <span>{{ isNative ? '通道状态' : '网关连接' }}</span>
          <el-tag v-if="isNative" type="success" size="small" effect="plain">自研直连</el-tag>
          <template v-else>
            <el-tag v-if="ov.gatewayReachable" type="success" size="small" effect="plain">可达</el-tag>
            <el-tag v-else type="danger" size="small" effect="plain">不可达</el-tag>
          </template>
        </div>
        <div class="card-bd">
          <!-- 自研模式下不显示网关地址与连通性：那个 URL 根本不参与收发，
               显示"连不上 18011"只会让人以为系统坏了。 -->
          <template v-if="isNative">
            <div class="kv"><span>通道类型</span><code>iLink 直连（内置）</code></div>
            <div class="kv">
              <span>协议</span><span class="ok">微信 ClawBot HTTP/JSON</span>
            </div>
            <div class="kv">
              <span>身份识别</span><span class="ok">可拿到 from_user_id</span>
            </div>
            <div v-if="ov.lastError" class="kv">
              <span>最近错误</span><span class="bad">{{ ov.lastError }}</span>
            </div>
          </template>
          <template v-else>
            <div class="kv"><span>网关地址</span><code>{{ ov.gatewayUrl || '—' }}</code></div>
            <div class="kv">
              <span>连接详情</span>
              <span :class="ov.gatewayReachable ? 'ok' : 'bad'">{{ ov.gatewayDetail || '—' }}</span>
            </div>
            <div class="kv"><span>最近心跳</span><span>{{ ov.lastHeartbeatAt || '—' }}</span></div>
            <div v-if="ov.lastError" class="kv">
              <span>最近错误</span><span class="bad">{{ ov.lastError }}</span>
            </div>
          </template>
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
            <el-table-column label="系统账号" width="150">
              <template #default="{ row }">
                <!-- 绑了账号就有自己的小明；没绑就用兜底身份。这里必须显示清楚，
                     否则用户不知道为什么"我跟他聊的明明是同一件事" -->
                <el-tag v-if="row.userId" type="success" size="small" effect="plain">
                  {{ userName(row.userId) }}
                </el-tag>
                <span v-else class="tiny muted">兜底身份</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="190">
              <template #default="{ row }">
                <el-button link size="small" @click="onBindUser(row)">
                  {{ row.userId ? '换绑' : '绑定账号' }}
                </el-button>
                <el-button link size="small" @click="onToggleUser(row)">
                  {{ row.allowed ? '停用' : '启用' }}
                </el-button>
                <el-button link type="danger" size="small" @click="onDeleteUser(row)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div class="tip">
            <template v-if="isNative">
              自研通道能拿到真实发送者标识，所以这里加的人才是真正的授权名单 ——
              不在名单里的人发消息会被直接拒绝并收到提示。
            </template>
            <template v-else>
              拿不到发送者标识时，系统取第一个「允许」的成员作为默认身份。
              单账号自用时通常只有一条，那就是你自己。
            </template>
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
          <el-table-column label="标题" min-width="120">
            <template #default="{ row }">{{ row.title || row.externalUserId }}</template>
          </el-table-column>
          <!-- 对方标识：加白名单时要照着填这个值，所以必须能直接看到、能复制 -->
          <el-table-column label="对方标识" min-width="200">
            <template #default="{ row }">
              <code class="copyable" @click.stop="copyId(row.externalUserId)">
                {{ row.externalUserId }}
              </code>
            </template>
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
        <template v-if="isNative">
          自研通道会带上真实的发送者标识（from_user_id），所以这里填的必须是对方的微信标识，
          否则它发来的消息会被当成"未授权"拒掉。
          <br />
          不知道自己的标识时，先扫码登录、给自己发一条消息，然后到「会话」里点进去看
          「对方标识」那一栏 —— 那里就是。
        </template>
        <template v-else>
          HTTP 模式下系统拿不到发送者标识，所以这个标识目前主要用于「默认身份」与将来网关升级后使用。
          如果你只有一个微信号，填你自己的标识即可。
        </template>
      </div>
      <template #footer>
        <el-button @click="userDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onAddUser">添加</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="bindDlg" title="绑定系统账号" width="520px">
      <el-form label-width="110px">
        <el-form-item label="微信标识">
          <code>{{ bindTarget?.externalUserId }}</code>
        </el-form-item>
        <el-form-item label="系统账号">
          <el-select v-model="bindUserId" clearable placeholder="不绑（用兜底身份）" style="width: 100%">
            <el-option
              v-for="u in sysUsers"
              :key="u.id"
              :label="(u.displayName || u.username) + '（' + u.username + '）'"
              :value="u.id"
            />
          </el-select>
          <div v-if="sysUserError" class="tiny" style="color: #f56c6c">
            读不到账号列表：{{ sysUserError }}
            <br />
            （绑定需要「用户管理」权限，请让管理员来绑，或给当前账号加上 user:view）
          </div>
        </el-form-item>
      </el-form>
      <div class="tip">
        绑定后，这个人发来的消息会用<b>他自己的</b>小明 —— 他的职责、性格、规则、记忆。
        不绑（或清空）就用兜底身份：所有没绑账号的人共用同一个小明。
        <br />
        改完立刻生效，不需要重启。
      </div>
      <template #footer>
        <el-button @click="bindDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSaveBind">保存</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="channelDlg" title="加一个微信号" width="520px">
      <el-form label-width="110px">
        <el-form-item label="名称">
          <el-input v-model="channelForm.displayName" placeholder="比如「客服号」「测试号」" />
        </el-form-item>
        <el-form-item label="归属账号">
          <el-select v-model="channelForm.ownerUserId" clearable placeholder="暂不指定" style="width: 100%">
            <el-option
              v-for="u in sysUsers"
              :key="u.id"
              :label="(u.displayName || u.username) + '（' + u.username + '）'"
              :value="u.id"
            />
          </el-select>
        </el-form-item>
      </el-form>
      <div class="tip">
        建好之后还需要<b>扫那个号的码</b>才算真正接上。归属账号的意思是：
        这个号收到的消息，默认用那个人的 AI 总管回复。
      </div>
      <template #footer>
        <el-button @click="channelDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSaveChannel">新建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="ownerDlg" title="改归属账号" width="480px">
      <el-form label-width="110px">
        <el-form-item label="微信号">
          <b>{{ ownerTarget?.displayName || ownerTarget?.channelKey }}</b>
        </el-form-item>
        <el-form-item label="归属账号">
          <el-select v-model="ownerUserId" clearable placeholder="收回成无主" style="width: 100%">
            <el-option
              v-for="u in sysUsers"
              :key="u.id"
              :label="(u.displayName || u.username) + '（' + u.username + '）'"
              :value="u.id"
            />
          </el-select>
          <div v-if="sysUserError" class="tiny" style="color: #f56c6c">
            读不到账号列表：{{ sysUserError }}
          </div>
        </el-form-item>
      </el-form>
      <div class="tip">
        这个号收到的消息，默认用归属人的 AI 总管回复。收回成无主就走默认身份。
      </div>
      <template #footer>
        <el-button @click="ownerDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSaveOwner">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getChannelOverview, checkChannel, updateChannel, addWhitelist,
  setWhitelistAllowed, deleteWhitelist, listChannelMessages, bindWhitelistUser,
  listChannels, createChannel, setChannelOwner, setChannelEnabled,
  type ChannelOverview, type ChannelSession, type ChannelUser, type ChannelMessage,
  type ChannelItem
} from '@/api/channel'
import {
  getLoginStatus, startLogin, pollLogin, logoutWeChat, getPollerStatus, togglePoller,
  type LoginStatus, type PollerStatus
} from '@/api/channelLogin'
import { listUserPicker, type PickableUser } from '@/api/user'

// ---- 扫码登录状态 ----
const login = ref<LoginStatus>({ loggedIn: false })
const poller = ref<PollerStatus>({ running: false, credentialCount: 0 })

// ---- 多微信号 ----
const channels = ref<ChannelItem[]>([])
// 当前选中的号。下面的登录/白名单/会话都只针对它，
// 所以必须是个显式状态，不能靠"默认渠道"隐式决定。
const currentKey = ref('')
const currentChannel = computed(() => channels.value.find((c) => c.channelKey === currentKey.value) || null)

const channelDlg = ref(false)
const channelForm = reactive({ displayName: '', ownerUserId: null as number | null })

const ownerDlg = ref(false)
const ownerTarget = ref<ChannelItem | null>(null)
const ownerUserId = ref<number | null>(null)

async function loadChannels() {
  try {
    const list = await listChannels()
    channels.value = list
    // 首次进入时选默认号（就是以前那一条），保持老用户的操作路径不变
    if (!currentKey.value && list.length) {
      const def = list.find((c) => c.isDefault) || list[0]
      currentKey.value = def.channelKey
    }
  } catch {
    channels.value = []
  }
}

async function onPickChannel(row: ChannelItem | null) {
  if (!row || row.channelKey === currentKey.value) return
  currentKey.value = row.channelKey
  // 切号后必须重拉：登录状态、白名单、会话、消息回放全都跟着号走，
  // 不重拉就会看到上一个号的白名单，改错人
  qrcode.value = ''
  qrImage.value = null
  qrContent.value = ''
  stopPoll()
  await loadLogin()
  await load()
}

function openChannelDlg() {
  channelForm.displayName = ''
  channelForm.ownerUserId = null
  channelDlg.value = true
  if (!sysUsers.value.length) void loadSysUsers()
}

async function onSaveChannel() {
  if (!channelForm.displayName.trim()) {
    ElMessage.warning('给这个微信号起个名字吧')
    return
  }
  saving.value = true
  try {
    const r = await createChannel({ ...channelForm })
    ElMessage.success('已新建「' + r.displayName + '」，扫码登录后即可使用')
    channelDlg.value = false
    await loadChannels()
    // 新建后直接切过去：用户刚建完就是想登它
    currentKey.value = r.channelKey
    await loadLogin()
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

function openOwnerDlg(row: ChannelItem) {
  ownerTarget.value = row
  ownerUserId.value = row.ownerUserId
  ownerDlg.value = true
  if (!sysUsers.value.length) void loadSysUsers()
}

async function onSaveOwner() {
  const t = ownerTarget.value
  if (!t) return
  saving.value = true
  try {
    await setChannelOwner(t.id, ownerUserId.value)
    ElMessage.success(ownerUserId.value ? '已改归属' : '已收回成无主')
    ownerDlg.value = false
    await loadChannels()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function onToggleChannel(row: ChannelItem) {
  const next = !row.enabled
  try {
    await ElMessageBox.confirm(
      next
        ? '重新启用「' + (row.displayName || row.channelKey) + '」？\n\n启用后它会重新开始轮询收消息。'
        : '停用「' +
            (row.displayName || row.channelKey) +
            '」？\n\n停用后这个号不再收消息，但凭据、白名单、聊天记录都保留，随时可以再启用。',
      next ? '确认启用' : '确认停用',
      { type: 'warning', confirmButtonText: next ? '启用' : '停用', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await setChannelEnabled(row.id, next)
    ElMessage.success(next ? '已启用' : '已停用')
    await loadChannels()
    if (row.channelKey === currentKey.value) await loadLogin()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

const loginStarting = ref(false)
const qrcode = ref('')
const qrImage = ref<string | null>(null)
/** 二维码的原文（liteapp URL）。画图失败时降级显示它。 */
const qrContent = ref('')
const qrStatus = ref('wait')
const qrError = ref<string | null>(null)
let loginId = ''
let pollTimer: number | null = null

const qrLabel = computed(() => {
  return (
    {
      wait: '等待扫码',
      scaned: '已扫码，请在手机上确认',
      confirmed: '登录成功',
      expired: '二维码已过期，请重新获取',
      error: '登录失败'
    }[qrStatus.value] ?? qrStatus.value
  )
})
const qrTagType = computed(() => {
  if (qrStatus.value === 'confirmed') return 'success'
  if (qrStatus.value === 'expired' || qrStatus.value === 'error') return 'danger'
  return 'warning'
})
/**
 * 二维码图片源。
 *
 * 后端已经在服务端把「要编码的内容」画成了 PNG 的 data URI
 * （微信返回的是 liteapp 网页链接，不是图片，直接当 <img src> 会裂图）。
 * 所以这里直接用，不再猜格式。
 */
const qrImageSrc = computed(() => qrImage.value || '')

async function loadLogin() {
  try {
    // 带上 channelKey：多个号时"登录状态"要问的是当前选中的那个号，
    // 不带的话拿到的是默认号的，界面上会显示成"已登录"而实际选中的号没登
    const key = currentKey.value || undefined
    login.value = await getLoginStatus(key)
    poller.value = await getPollerStatus()
  } catch {
    // 登录状态拿不到不影响其它区块
  }
}

function stopPoll() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

async function onStartLogin() {
  loginStarting.value = true
  qrError.value = null
  try {
    const r = await startLogin(currentKey.value || undefined)
    loginId = r.loginId
    qrcode.value = r.qrcode
    qrImage.value = r.qrcodeImage
    qrContent.value = r.qrcodeContent || ''
    qrStatus.value = r.status || 'wait'
    // 每 2 秒查一次。服务端做的是单次查询，不用长轮询堆连接。
    stopPoll()
    pollTimer = window.setInterval(async () => {
      try {
        const p = await pollLogin(loginId)
        qrStatus.value = p.status
        if (p.error) qrError.value = p.error
        if (p.status === 'confirmed') {
          stopPoll()
          ElMessage.success('登录成功')
          await loadLogin()
          await load()
          qrcode.value = ''
          qrImage.value = null
          qrContent.value = ''
        } else if (p.status === 'expired') {
          stopPoll()
        }
      } catch (e) {
        qrError.value = (e as Error).message
        stopPoll()
      }
    }, 2000)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loginStarting.value = false
  }
}

async function onLogout() {
  try {
    await ElMessageBox.confirm(
      '退出登录后，这个微信号将不再接收与回复消息。\n\n随时可以重新扫码登录。',
      '确认退出',
      { type: 'warning', confirmButtonText: '退出', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await logoutWeChat(currentKey.value || undefined)
    ElMessage.success('已退出登录')
    await loadLogin()
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onTogglePoller() {
  try {
    const r = await togglePoller(!poller.value.running)
    poller.value = { ...poller.value, running: r.running }
    ElMessage.success(r.running ? '轮询已启动' : '轮询已暂停')
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

const ov = ref<ChannelOverview>({ configured: false })
const checking = ref(false)
const saving = ref(false)
const userDlg = ref(false)
const msgDrawer = ref(false)
const messages = ref<ChannelMessage[]>([])
const currentSession = ref<ChannelSession | null>(null)
const userForm = reactive({ externalUserId: '', displayName: '', note: '' })

// 绑定弹窗：把微信标识挂到某个系统账号上，那个人就用他自己的小明
const bindDlg = ref(false)
const bindTarget = ref<ChannelUser | null>(null)
const bindUserId = ref<number | null>(null)
const sysUsers = ref<PickableUser[]>([])
// 拉不到账号列表时要如实说明原因。静默显示空下拉框，
// 用户只会以为"系统里一个账号都没有"，而实际是权限不够。
const sysUserError = ref('')

/**
 * 系统账号列表。取不到时不让整个页面挂掉 ——
 * 白名单的其它操作（启用/停用/删除）跟这个无关，没必要一起坏。
 */
async function loadSysUsers() {
  sysUserError.value = ''
  try {
    sysUsers.value = await listUserPicker()
  } catch (e) {
    sysUsers.value = []
    sysUserError.value = (e as Error).message || '读取账号列表失败'
  }
}

/** 账号 id → 显示名，查不到就显示 id，别显示空让人以为没绑上。 */
function userName(id: number) {
  const u = sysUsers.value.find((x) => x.id === id)
  return u ? u.displayName || u.username : `账号 ${id}`
}

const statusLabel = computed(() => {
  const s = ov.value.status
  return (
    { CONNECTED: '已连接', DISCONNECTED: '未连接', ERROR: '异常', DISABLED: '已停用' }[s || ''] ?? s ?? '未知'
  )
})
/**
 * 是否走自研通道。
 *
 * 这个判断决定页面上要不要显示"网关连接"那张卡 —— 自研模式下 gateway_url
 * 根本不参与收发，显示"连不上 18011"会让人以为系统坏了。
 */
const isNative = computed(() => (ov.value.transport ?? 'NATIVE') === 'NATIVE')

const statusType = computed(() => {
  const s = ov.value.status
  if (s === 'CONNECTED') return 'success'
  if (s === 'ERROR') return 'danger'
  return 'info'
})

async function load() {
  try {
    ov.value = await getChannelOverview(currentKey.value || undefined)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onCheck() {
  checking.value = true
  try {
    const r = await checkChannel(currentKey.value || undefined)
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
    await updateChannel({ allowUnknown: v ? 1 : 0 }, currentKey.value || undefined)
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
    await addWhitelist({ ...userForm }, currentKey.value || undefined)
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

async function onDeleteUser(row: ChannelUser) {  try {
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

function onBindUser(row: ChannelUser) {
  bindTarget.value = row
  bindUserId.value = row.userId
  bindDlg.value = true
  if (!sysUsers.value.length) {
    void loadSysUsers()
  }
}

async function onSaveBind() {
  const t = bindTarget.value
  if (!t) return
  saving.value = true
  try {
    await bindWhitelistUser(t.id, bindUserId.value)
    ElMessage.success(bindUserId.value ? '已绑定，对方下次发消息起就用自己的 AI 身份' : '已解绑，将退回兜底身份')
    bindDlg.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

/**
 * 复制对方标识。
 *
 * 加白名单时要照着填这个值 —— 手动抄一长串 wxid 很容易错一位，
 * 而错一位的后果是对方的消息被当未授权拒掉，很难排查。
 */
async function copyId(id: string) {
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success('已复制：' + id)
  } catch {
    // 非 https / 无剪贴板权限时会失败，退化成提示用户手动选
    ElMessage.warning('复制失败，请手动选中复制：' + id)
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

onMounted(async () => {
  // 先拿号列表：currentKey 由它决定，后面所有请求都要带上
  await loadChannels()
  await load()
  await loadLogin()
  // 预取账号列表：表格里「系统账号」那一列要用它把 id 转成人名
  await loadSysUsers()
})

// 离开页面必须清掉定时器，否则轮询会一直跑（切到别的页仍在请求）
onUnmounted(stopPoll)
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
  color: var(--ink-600);
  font-size: 13px;
}
.grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}
.card {
  background: var(--bg-surface);
  border-radius: 8px;
  border: 1px solid var(--border);
}
.card-hd {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 16px;
  border-bottom: 1px solid var(--brand-50);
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
  color: var(--ink-500);
}
.ok {
  color: var(--success);
}
.bad {
  color: var(--danger);
}
.tip {
  margin-top: 10px;
  padding: 8px 10px;
  background: var(--warning-bg);
  border-radius: 6px;
  font-size: 12px;
  color: var(--ink-500);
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
  color: var(--ink-500);
}
.msg {
  margin-bottom: 14px;
  padding: 10px 12px;
  border-radius: 8px;
  max-width: 92%;
}
.msg-in {
  background: var(--ink-100);
}
.msg-out {
  background: var(--brand-50);
  margin-left: auto;
}
.msg-hd {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 6px;
  font-size: 12px;
  color: var(--ink-500);
}
.msg-body {
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}

.login-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 20px;
}
.login-info {
  flex: 1;
  min-width: 0;
}
.login-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}
.qr-wrap {
  display: flex;
  gap: 18px;
  align-items: center;
}
.qr {
  width: 180px;
  height: 180px;
  object-fit: contain;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-surface);
}
.qr-fallback {
  max-width: 320px;
}
.qr-code {
  display: block;
  word-break: break-all;
  font-size: 11px;
  color: var(--ink-600);
  background: var(--bg-subtle);
  padding: 6px 8px;
  border-radius: 4px;
}
.qr-state {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.copyable {
  cursor: pointer;
  font-size: 12px;
  word-break: break-all;
}
.copyable:hover {
  color: var(--brand-500);
  text-decoration: underline;
}
</style>
