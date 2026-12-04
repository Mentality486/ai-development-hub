<template>
  <div class="page">
    <!-- 微信号选择条：一个号 = 一条渠道。多号时靠它区分"登录到哪一个" -->
    <div class="chs">
      <button
        v-for="c in channels"
        :key="c.channelKey"
        class="ch"
        :class="{ 'is-on': c.channelKey === currentKey }"
        @click="onPickChannel(c)"
      >
        <span class="ch__dot" :class="c.loggedIn ? 'ch__dot--ok' : 'ch__dot--off'" />
        <span class="ch__body">
          <span class="ch__name">
            {{ c.displayName || c.channelKey }}
            <span v-if="c.isDefault" class="ch__def">默认</span>
          </span>
          <span class="ch__meta">
            {{ c.loggedIn ? '已登录' : '未登录' }} · {{ c.whitelistCount }} 人在白名单
          </span>
        </span>
      </button>
      <button class="ch ch--add" @click="openChannelDlg">
        <span class="ch__plus">+</span>
        <span class="ch__body"><span class="ch__name">加一个号</span></span>
      </button>
    </div>

    <!-- 当前号的工具栏 -->
    <div class="bar">
      <div class="bar__left">
        <span class="state" :class="'state--' + statusTone">
          <i class="state__dot" />{{ statusLabel }}
        </span>
        <b class="bar__name">{{ currentChannel?.displayName || currentChannel?.channelKey || '未配置渠道' }}</b>
        <span v-if="currentChannel?.botId" class="bar__id mono">{{ currentChannel.botId }}</span>
        <span class="bar__poll" :class="{ 'is-off': !poller.running }">
          <i class="dot" :class="poller.running ? 'dot--ok' : 'dot--off'" />
          轮询{{ poller.running ? '运行中' : '已停止' }}
          <template v-if="poller.credentialCount"> · {{ poller.credentialCount }} 个凭据</template>
        </span>
      </div>
      <div class="bar__acts">
        <el-button v-if="currentChannel" size="small" text @click="openOwnerDlg(currentChannel)">改归属</el-button>
        <el-button v-if="currentChannel" size="small" text @click="onToggleChannel(currentChannel)">
          {{ currentChannel.enabled ? '停用' : '启用' }}
        </el-button>
        <el-button size="small" :loading="checking" @click="onCheck">检查连接</el-button>
        <el-button size="small" type="primary" @click="load">刷新</el-button>
      </div>
    </div>

    <div class="cols">
      <!-- 扫码登录 -->
      <section class="panel">
        <header class="panel__head">
          <h2 class="panel__title">微信登录</h2>
          <span class="pill" :class="login.loggedIn ? 'pill--ok' : 'pill--mute'">
            {{ login.loggedIn ? '已登录' : '未登录' }}
          </span>
        </header>

        <template v-if="login.loggedIn">
          <dl class="facts">
            <div class="facts__row">
              <dt>机器人 ID</dt>
              <dd class="mono">{{ login.botId || '—' }}</dd>
            </div>
            <div class="facts__row">
              <dt>接口基址</dt>
              <dd class="mono">{{ login.baseUrl || '默认' }}</dd>
            </div>
            <div class="facts__row">
              <dt>最近拉取</dt>
              <dd class="mono">{{ fmtTime(login.lastPollAt) }}</dd>
            </div>
            <div v-if="login.lastError" class="facts__row">
              <dt>最近错误</dt>
              <dd class="bad">{{ login.lastError }}</dd>
            </div>
          </dl>
          <div class="acts">
            <el-button size="small" @click="onTogglePoller">
              {{ poller.running ? '暂停轮询' : '启动轮询' }}
            </el-button>
            <el-button size="small" type="danger" plain @click="onLogout">退出登录</el-button>
          </div>
        </template>

        <template v-else>
          <div v-if="!qrcode" class="login-idle">
            <p class="login-idle__text">
              点「扫码登录」，用微信扫一下即可接入。
              <b>不需要装 Go、不需要编译任何程序</b> —— 协议已内置在系统里。
            </p>
            <el-button size="small" type="primary" :loading="loginStarting" @click="onStartLogin">
              扫码登录
            </el-button>
          </div>

          <div v-else class="qr-wrap">
            <img v-if="qrImageSrc" :src="qrImageSrc" alt="微信登录二维码" class="qr" />
            <div v-else class="qr-fallback">
              <p class="tiny muted">二维码图片生成失败，请用手机浏览器打开下面的链接完成扫码：</p>
              <code class="qr-code">{{ qrContent || qrcode }}</code>
            </div>
            <div class="qr-state">
              <span class="pill" :class="{
                'pill--ok': qrStatus === 'confirmed',
                'pill--bad': qrStatus === 'expired' || qrStatus === 'error',
                'pill--warn': qrStatus === 'wait' || qrStatus === 'scaned',
              }">{{ qrLabel }}</span>
              <span v-if="qrError" class="tiny bad">{{ qrError }}</span>
              <el-button size="small" :loading="loginStarting" @click="onStartLogin">重新获取</el-button>
            </div>
          </div>
        </template>
      </section>

      <!-- 通道状态 -->
      <section class="panel">
        <header class="panel__head">
          <h2 class="panel__title">{{ isNative ? '通道状态' : '网关连接' }}</h2>
          <span v-if="isNative" class="pill pill--ok">自研直连</span>
          <span v-else class="pill" :class="ov.gatewayReachable ? 'pill--ok' : 'pill--bad'">
            {{ ov.gatewayReachable ? '可达' : '不可达' }}
          </span>
        </header>

        <!--
          自研模式下不显示网关地址与连通性：那个 URL 根本不参与收发，
          显示"连不上 18011"只会让人以为系统坏了。
        -->
        <dl class="facts">
          <template v-if="isNative">
            <div class="facts__row">
              <dt>通道类型</dt>
              <dd>iLink 直连（内置）</dd>
            </div>
            <div class="facts__row">
              <dt>协议</dt>
              <dd>微信 ClawBot HTTP/JSON</dd>
            </div>
            <div class="facts__row">
              <dt>身份识别</dt>
              <dd class="good">可拿到 from_user_id</dd>
            </div>
          </template>
          <template v-else>
            <div class="facts__row">
              <dt>网关地址</dt>
              <dd class="mono">{{ ov.gatewayUrl || '—' }}</dd>
            </div>
            <div class="facts__row">
              <dt>连接详情</dt>
              <dd :class="ov.gatewayReachable ? 'good' : 'bad'">{{ ov.gatewayDetail || '—' }}</dd>
            </div>
            <div class="facts__row">
              <dt>最近心跳</dt>
              <dd class="mono">{{ fmtTime(ov.lastHeartbeatAt) }}</dd>
            </div>
          </template>
          <div v-if="ov.lastError" class="facts__row">
            <dt>最近错误</dt>
            <dd class="bad">{{ ov.lastError }}</dd>
          </div>
        </dl>

        <!-- 危险开关：独立成块，右侧一直在，不用滚到页面底部才看见 -->
        <div class="danger-switch" :class="{ 'is-on': !!ov.allowUnknown }">
          <div class="danger-switch__text">
            <b>放行未知用户</b>
            <span>
              开启后，任何能给这个微信号发消息的人都能指挥 Agent。
              默认关闭，开启前请确认这是你要的。
            </span>
          </div>
          <el-switch
            :model-value="!!ov.allowUnknown"
            size="small"
            @change="(v: boolean) => onToggleAllowUnknown(v)"
          />
        </div>

        <p class="panel__note">
          <button class="link" @click="idHelp = !idHelp">
            身份来源是怎么判断的？{{ idHelp ? '收起' : '展开' }}
          </button>
        </p>
        <div v-if="idHelp" class="note">
          自研通道直连微信 iLink 协议，<code>getupdates</code> 的响应里带
          <code>from_user_id</code>，所以会话会标为 <b>IDENTIFIED</b>（真拿到标识），不同的人不会串上下文。
          只有在用旧的 WeClaw HTTP 网关模式时，才会退化成 <b>INFERRED</b>（按默认用户推断）——
          那种模式下它只发 <code>{"model", "messages"}</code>，不传发送者。核实见
          <code>docs/WeClaw协议核实报告.md</code>。
        </div>
      </section>
    </div>

    <!-- 白名单 -->
    <section class="panel">
      <header class="panel__head">
        <div>
          <h2 class="panel__title">白名单 <span class="panel__count">{{ ov.whitelistCount ?? 0 }} 人</span></h2>
          <p class="panel__sub">
            {{ isNative
              ? '自研通道能拿到真实发送者标识，这里加的人才是真正的授权名单 —— 不在名单里的人发消息会被直接拒绝。'
              : '拿不到发送者标识时，系统取第一个「允许」的成员作为默认身份。单账号自用时通常只有一条。' }}
          </p>
        </div>
        <el-button size="small" type="primary" @click="openUserDlg">添加</el-button>
      </header>

      <el-table :data="ov.whitelist || []" size="small" empty-text="还没有白名单成员">
        <el-table-column label="微信标识" min-width="230">
          <template #default="{ row }">
            <div class="wxid">
              <code class="mono copyable" @click.stop="copyId(row.externalUserId)">{{ row.externalUserId }}</code>
              <span v-if="row.displayName" class="wxid__name">{{ row.displayName }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="88">
          <template #default="{ row }">
            <span class="pill" :class="row.allowed ? 'pill--ok' : 'pill--mute'">
              {{ row.allowed ? '允许' : '停用' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="系统账号" width="160">
          <template #default="{ row }">
            <!-- 绑了账号就有自己的小明；没绑就用兜底身份。这里必须显示清楚，
                 否则用户不知道为什么"我跟他聊的明明是同一件事" -->
            <span v-if="row.userId" class="pill pill--brand">{{ userName(row.userId) }}</span>
            <span v-else class="dim">兜底身份</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="176" align="right">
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
    </section>

    <!-- 被拒记录 -->
    <section v-if="rejects.length" class="panel">
      <header class="panel__head">
        <div>
          <h2 class="panel__title">
            被拒记录 <span class="panel__count">{{ rejects.length }}</span>
          </h2>
          <p class="panel__sub">
            不在白名单里发来的消息。想放谁进来，直接把下面那行标识加到白名单。
          </p>
        </div>
        <el-button size="small" @click="onClearRejects">全部清空</el-button>
      </header>

      <!--
        这块存在的理由很具体：用户被拒之后回你一句"我不知道自己标识是什么"，
        而拒绝发生在建会话之前，被拒消息不进 hub_message —— 会话页里根本没有。
        标识只能在这里看到。
      -->
      <el-table :data="rejects" size="small" empty-text="没有被拒记录">
        <el-table-column label="对方标识" min-width="240">
          <template #default="{ row }">
            <code class="mono copyable" @click.stop="copyId(row.externalUserId)">
              {{ row.externalUserId }}
            </code>
          </template>
        </el-table-column>
        <el-table-column label="内容" min-width="180">
          <template #default="{ row }">
            <span class="dim">{{ row.content || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="拒因" min-width="150">
          <template #default="{ row }">
            <span class="dim">{{ row.reason || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="次数" width="70" align="right">
          <template #default="{ row }">
            <el-tooltip :content="'首次：' + fmtTimeSec(row.firstAt)" placement="top">
              <span class="mono">{{ row.hitCount }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="最近" width="96">
          <template #default="{ row }">
            <span class="mono dim">{{ fmtAgo(row.lastAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" align="right">
          <template #default="{ row }">
            <el-button link size="small" type="primary" @click="onAdmitReject(row)">
              加白名单
            </el-button>
            <el-button link size="small" @click="onClearOneReject(row)">清除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 会话 -->
    <section class="panel">
      <header class="panel__head">
        <h2 class="panel__title">会话 <span class="panel__count">{{ (ov.sessions || []).length }}</span></h2>
        <span class="panel__sub">点一行看消息回放</span>
      </header>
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
        <el-table-column label="对方标识" min-width="210">
          <template #default="{ row }">
            <code class="mono copyable" @click.stop="copyId(row.externalUserId)">
              {{ row.externalUserId }}
            </code>
          </template>
        </el-table-column>
        <el-table-column label="身份来源" width="104">
          <template #default="{ row }">
            <el-tooltip
              :content="
                row.identitySource === 'IDENTIFIED'
                  ? '请求里带了发送者标识，会话归属可信'
                  : 'HTTP 模式不带发送者标识，按默认白名单用户推断 —— 多人共用同一个微信号时会串上下文'
              "
            >
              <span class="pill" :class="row.identitySource === 'IDENTIFIED' ? 'pill--ok' : 'pill--warn'">
                {{ row.identitySource === 'IDENTIFIED' ? '已识别' : '推断' }}
              </span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column prop="messageCount" label="消息数" width="84" align="right" />
        <el-table-column label="最近消息" width="168">
          <template #default="{ row }">
            <!-- 之前直接渲染 lastMessageAt，界面上是 2026-12-03T10:08:10.285 这种原文 -->
            <el-tooltip v-if="row.lastMessageAt" :content="fmtTimeSec(row.lastMessageAt)" placement="top">
              <span class="mono dim">{{ fmtAgo(row.lastMessageAt) }}</span>
            </el-tooltip>
            <span v-else class="dash">—</span>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 消息回放 -->
    <el-drawer v-model="msgDrawer" :title="`消息回放 · ${currentSession?.title || ''}`" size="620px">
      <div v-if="messages.length === 0" class="blank">这个会话还没有消息</div>
      <!--
        最新的在最上面。后端返回的是正序（早 → 晚），这里反一下：
        回放是个"查最新"的动作 —— 打开就想看刚说了什么，不该滚到底才能看见。
        用 computed 反转而不是就地 messages.reverse()：就地反转会改到原数组，
        下次打开同一个会话时顺序就乱了（而且关掉再开是同一个数组引用）。
      -->
      <div
        v-for="m in newestFirst"
        :key="m.id"
        class="msg"
        :class="m.direction === 'IN' ? 'msg--in' : 'msg--out'"
      >
        <div class="msg__hd">
          <!--
            这里不能用「小明」也不能用当前登录人那个 AI 的名字：
            回放的是别人的会话，回话的是**那个号绑定的账号自己的** AI。
            名字得按会话查，代价（每个会话多一次请求）不值得，所以用中性的「AI」。
          -->
          <span class="msg__who">{{ m.direction === 'IN' ? '用户' : 'AI' }}</span>
          <span class="mono dim">{{ fmtTimeSec(m.createdAt) }}</span>
          <!--
            SENT 是正常；QUEUED 是进了待发箱；SKIPPED 是"按设计不主动推送"
            （比如 WeClaw 的 HTTP 模式拿不到发送者标识）。SKIPPED 不能用
            红色 —— 它不是故障，标红会让人去查好的通道。
          -->
          <span
            v-if="m.direction === 'OUT' && m.sendStatus !== 'SENT'"
            class="pill"
            :class="'pill--' + sendTone(m.sendStatus)"
          >
            {{ sendText(m.sendStatus) }}
          </span>
        </div>
        <div class="msg__body">{{ m.content }}</div>
        <div v-if="m.sendError" class="tiny bad">{{ m.sendError }}</div>
      </div>
    </el-drawer>

    <!-- 白名单成员 -->
    <el-dialog v-model="userDlg" title="添加白名单成员" width="520px">
      <el-form label-width="96px">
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
      <p class="dlg-tip">
        <template v-if="isNative">
          自研通道会带上真实的发送者标识（from_user_id），所以这里填的必须是对方的微信标识，
          否则它发来的消息会被当成"未授权"拒掉。<br />
          标识形如 <code>o9cq80xxxxxx@im.wechat</code>。
          <b>最省事的拿法：让对方直接发一条消息，被拒时机器人会把他的标识回给他</b>，
          把提示里括号内那串抄过来即可。<br />
          没被拒过、也没有提示可抄时，才去「会话」里看 —— 但被拒的消息不会建立会话，
          所以那条路只在"标识对、只是权限停用了"时有用。
        </template>
        <template v-else>
          HTTP 模式下系统拿不到发送者标识，所以这个标识目前主要用于「默认身份」与将来网关升级后使用。
          如果你只有一个微信号，填你自己的标识即可。
        </template>
      </p>
      <template #footer>
        <el-button @click="userDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onAddUser">添加</el-button>
      </template>
    </el-dialog>

    <!-- 绑定系统账号 -->
    <el-dialog v-model="bindDlg" title="绑定系统账号" width="520px">
      <el-form label-width="96px">
        <el-form-item label="微信标识">
          <code class="mono">{{ bindTarget?.externalUserId }}</code>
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
          <div v-if="sysUserError" class="tiny bad" style="margin-top: 4px">
            读不到账号列表：{{ sysUserError }}
            <br />（绑定需要 user:view 权限，请让管理员来绑）
          </div>
        </el-form-item>
      </el-form>
      <p class="dlg-tip">
        绑定后，这个人发来的消息会用<b>他自己的</b> AI 总管 —— 他的职责、性格、规则、记忆。
        不绑（或清空）就用兜底身份：所有没绑账号的人共用同一个 AI 总管。改完立刻生效，不需要重启。
      </p>
      <template #footer>
        <el-button @click="bindDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSaveBind">保存</el-button>
      </template>
    </el-dialog>

    <!-- 新建微信号 -->
    <el-dialog v-model="channelDlg" title="加一个微信号" width="520px">
      <el-form label-width="96px">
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
      <p class="dlg-tip">
        建好之后还需要<b>扫那个号的码</b>才算真正接上。归属账号的意思是：
        这个号收到的消息，默认用那个人的 AI 总管回复。
      </p>
      <template #footer>
        <el-button @click="channelDlg = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSaveChannel">新建</el-button>
      </template>
    </el-dialog>

    <!-- 改归属 -->
    <el-dialog v-model="ownerDlg" title="改归属账号" width="480px">
      <el-form label-width="96px">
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
          <div v-if="sysUserError" class="tiny bad" style="margin-top: 4px">
            读不到账号列表：{{ sysUserError }}
          </div>
        </el-form-item>
      </el-form>
      <p class="dlg-tip">这个号收到的消息，默认用归属人的 AI 总管回复。收回成无主就走默认身份。</p>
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
  listChannelRejects, clearChannelRejects,
  type ChannelOverview, type ChannelSession, type ChannelUser, type ChannelMessage,
  type ChannelItem, type ChannelReject
} from '@/api/channel'
import {
  getLoginStatus, startLogin, pollLogin, logoutWeChat, getPollerStatus, togglePoller,
  type LoginStatus, type PollerStatus
} from '@/api/channelLogin'
import { listUserPicker, type PickableUser } from '@/api/user'
import { fmtAgo, fmtTime, fmtTimeSec } from '@/utils/time'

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

/** 「身份来源」那段长说明默认收起：它是解释性文字，不是每天要看的东西。 */
const idHelp = ref(false)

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
/**
 * 当前这轮扫码的代号。
 *
 * 每次点「扫码登录 / 重新获取」都换一个。上一轮发出去的请求迟到了，
 * 靠它认出来并丢掉 —— 只 clearTimeout 是挡不住**已经发出去**的那一次请求的。
 */
let pollToken = 0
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
  // 换代号，让已经在路上那一次请求的结果作废
  pollToken++
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

/**
 * 轮询扫码状态。
 *
 * <p><b>为什么是 setTimeout 链而不是 setInterval</b>：微信侧的
 * `get_qrcode_status` 是长轮询，服务端会把请求挂住约 30 秒才返回
 * （实测单次 30.1 秒）。以前这里用 `setInterval(…, 2000)`，2 秒发一次、
 * 每次 30 秒才回，30 秒内会叠出十几个在途请求。用户扫码确认后这些请求
 * 几乎同时带着 `confirmed` 返回，于是页面弹出好几个「登录成功」。
 *
 * <p>改成「上一次回来之后，歇 INTERVAL 再发下一次」，任一时刻只有一个在途，
 * 终态只可能被处理一次。这也顺带省掉了那十几个白跑的请求。
 */
const POLL_INTERVAL_MS = 1000

function schedulePoll(token: number) {
  pollTimer = window.setTimeout(() => void pollOnce(token), POLL_INTERVAL_MS)
}

async function pollOnce(token: number): Promise<void> {
  if (token !== pollToken) return
  try {
    const p = await pollLogin(loginId)
    // 等结果的这段时间里用户可能又点了一次「重新获取」，这次的结果已经过期
    if (token !== pollToken) return
    qrStatus.value = p.status
    if (p.error) qrError.value = p.error
    if (p.status === 'confirmed') {
      // 先停轮询再弹提示：stopPoll 会换代号，后续迟到的响应不再走到这里
      stopPoll()
      ElMessage.success('登录成功')
      await loadLogin()
      await load()
      qrcode.value = ''
      qrImage.value = null
      qrContent.value = ''
      return
    }
    if (p.status === 'expired' || p.status === 'error') {
      stopPoll()
      return
    }
    schedulePoll(token)
  } catch (e) {
    if (token !== pollToken) return
    qrError.value = (e as Error).message
    stopPoll()
  }
}

async function onStartLogin() {
  loginStarting.value = true
  qrError.value = null
  // 先停掉可能还在跑的上一次轮询，再换新代号
  stopPoll()
  const token = pollToken
  try {
    const r = await startLogin(currentKey.value || undefined)
    loginId = r.loginId
    qrcode.value = r.qrcode
    qrImage.value = r.qrcodeImage
    qrContent.value = r.qrcodeContent || ''
    qrStatus.value = r.status || 'wait'
    schedulePoll(token)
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

/** 出站消息的结果标签。SKIPPED 是灰的：它表示"按设计没发"，不是故障。 */
function sendTone(status: string) {
  if (status === 'QUEUED') return 'warn'
  if (status === 'SKIPPED') return 'mute'
  return 'bad'
}

function sendText(status: string) {
  if (status === 'QUEUED') return '待发箱'
  if (status === 'SKIPPED') return '未主动推送'
  return '失败'
}
const messages = ref<ChannelMessage[]>([])
const currentSession = ref<ChannelSession | null>(null)
/**
 * 回放按"最新的一轮在上"展示。
 *
 * <p><b>为什么不是整个数组反一下</b>：那样会把每一组问答内部也倒过来 ——
 * AI 的回复跑到用户的提问上面。截图里就是「AI 10:23:32」压在「用户 10:23:28」之上，
 * 逻辑上讲不通（回话的轮次不可能早于问话）。用户看到的第一反应是"时间标错了"。
 *
 * <p>所以按"轮"反转：一轮 = 一条用户消息 + 它后面紧邻的 AI 回复（可能有好几条）。
 * 组与组之间最新的在前，组内仍然是用户先说、AI 后答。
 *
 * <p>不能就地 reverse：那会改到 messages 本身，关掉抽屉再打开同一个会话顺序就翻回去了。
 */
const newestFirst = computed(() => {
  const list = messages.value
  if (list.length === 0) return [] as ChannelMessage[]
  // 先按"用户消息"切段。开头若有不属于任何一轮的消息（比如只回了没问的
  // 历史脏数据），自成一段放在最后 —— 它没有对应的提问，不该被顶到最上面冒充最新一轮。
  const rounds: ChannelMessage[][] = []
  let cur: ChannelMessage[] | null = null
  for (const m of list) {
    if (m.direction === 'IN') {
      cur = [m]
      rounds.push(cur)
    } else if (cur) {
      cur.push(m)
    } else {
      rounds.push([m])
    }
  }
  return rounds.reverse().flat()
})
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
/** 连接状态三档，用来决定左上角那颗色点。 */
const statusTone = computed(() => {
  const s = ov.value.status
  if (s === 'CONNECTED') return 'ok'
  if (s === 'ERROR') return 'bad'
  return 'mute'
})
/**
 * 是否走自研通道。
 *
 * 这个判断决定页面上要不要显示"网关连接"那张卡 —— 自研模式下 gateway_url
 * 根本不参与收发，显示"连不上 18011"会让人以为系统坏了。
 */
const isNative = computed(() => (ov.value.transport ?? 'NATIVE') === 'NATIVE')

// ---- 被拒记录 ----
/** 最近被白名单拒掉的来信。这里是拿到「对方标识」的唯一入口。 */
const rejects = ref<ChannelReject[]>([])

async function loadRejects() {
  if (!currentKey.value) {
    rejects.value = []
    return
  }
  try {
    rejects.value = await listChannelRejects(currentKey.value)
  } catch {
    // 取不到就空着 —— 这是辅助信息，不该让整页报错
    rejects.value = []
  }
}

async function load() {
  try {
    ov.value = await getChannelOverview(currentKey.value || undefined)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
  await loadRejects()
}

async function onCheck() {
  checking.value = true
  try {
    const r = await checkChannel(currentKey.value || undefined)
    if (r.reachable) {
      ElMessage.success(r.detail)
    } else {
      // 不可达是最常见的故障（网关没启动），把原因原样给出来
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

function openUserDlg() {
  userForm.externalUserId = ''
  userForm.displayName = ''
  userForm.note = ''
  userDlg.value = true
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

/**
 * 把一条被拒记录直接加进白名单，然后清掉这条记录。
 *
 * 顺序不能反：先加白名单再清记录。反过来的话，加白名单失败时记录已经没了，
 * 那串标识就彻底找不回来 —— 用户又得再发一条消息被拒一次。
 */
async function onAdmitReject(row: ChannelReject) {
  try {
    await addWhitelist({ externalUserId: row.externalUserId, displayName: '', note: '从被拒记录加入' },
      currentKey.value || undefined)
    ElMessage.success('已加入白名单，对方可以直接发消息了')
    await clearChannelRejects(currentKey.value, row.externalUserId)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
  // 无论加白名单成没成，都按库里的真实情况刷新
  await load()
}

async function onClearOneReject(row: ChannelReject) {
  try {
    await clearChannelRejects(currentKey.value, row.externalUserId)
    await loadRejects()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onClearRejects() {
  try {
    await ElMessageBox.confirm(
      '清空后这些标识就找不回来了 —— 只能等对方再发一条消息。只会清本地记录，不影响白名单。',
      '确认清空被拒记录',
      { type: 'warning', confirmButtonText: '清空', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const n = await clearChannelRejects(currentKey.value)
    ElMessage.success('已清空 ' + n + ' 条')
    await loadRejects()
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
.page {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

/* ------------------------------------------------------------------ 号选择条 */
.chs {
  display: flex;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.ch {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 9px var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--bg-surface);
  cursor: pointer;
  text-align: left;
  transition: border-color 0.15s, background 0.15s;
  min-width: 172px;
}
.ch:hover {
  border-color: var(--brand-200);
}
/* 选中的号用淡蓝底 + 蓝边，和未选中的白卡区分开 */
.ch.is-on {
  border-color: var(--brand-500);
  background: var(--brand-50);
}
.ch__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex: none;
}
.ch__dot--ok {
  background: var(--success);
  box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.12);
}
.ch__dot--off {
  background: var(--ink-300);
}
.ch__body {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.ch__name {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--ink-800);
}
.ch__def {
  font-size: 9px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--ink-100);
  color: var(--ink-500);
  font-weight: 400;
}
.ch__meta {
  font-size: 11px;
  color: var(--ink-400);
  white-space: nowrap;
}
.ch--add {
  border-style: dashed;
  color: var(--ink-400);
  justify-content: center;
  min-width: 120px;
}
.ch__plus {
  font-size: var(--text-md);
  line-height: 1;
}

/* ------------------------------------------------------------------ 工具栏 */
.bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding: 0 var(--space-1);
  flex-wrap: wrap;
}
.bar__left {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
  flex-wrap: wrap;
}
.bar__name {
  font-size: var(--text-sm);
  color: var(--ink-800);
}
.bar__id {
  font-size: 11px;
  color: var(--ink-400);
}
.bar__poll {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--ink-400);
}
.dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
}
.dot--ok {
  background: var(--success);
}
.dot--off {
  background: var(--ink-300);
}
.bar__acts {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

/* 连接状态胶囊 */
.state {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  padding: 2px 8px;
  border-radius: var(--radius-full);
  background: var(--bg-subtle);
  color: var(--ink-500);
}
.state__dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}
.state--ok {
  background: var(--success-bg);
  color: var(--success-dark);
}
.state--bad {
  background: var(--danger-bg);
  color: var(--danger-dark);
}

/* ------------------------------------------------------------------ 面板 */
.cols {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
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
}
.panel__title {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--ink-900);
}
.panel__count {
  font-size: 11px;
  font-weight: 400;
  color: var(--ink-400);
  font-variant-numeric: tabular-nums;
}
.panel__sub {
  margin: 3px 0 0;
  font-size: 11px;
  color: var(--ink-400);
  line-height: 1.65;
  max-width: 720px;
}
.panel__note {
  margin: var(--space-3) 0 0;
}

/* 键值表：比 el-descriptions 边框少一层，行高更紧 */
.facts {
  margin: 0;
  display: flex;
  flex-direction: column;
}
.facts__row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
  padding: 6px 0;
  font-size: var(--text-xs);
}
.facts__row + .facts__row {
  border-top: 1px dashed var(--border);
}
.facts dt {
  color: var(--ink-400);
  flex: none;
}
.facts dd {
  margin: 0;
  color: var(--ink-800);
  text-align: right;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

/* 登录空闲态 */
.login-idle {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
}
.login-idle__text {
  margin: 0;
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-500);
}
.login-idle__text b {
  color: var(--ink-700);
}

.qr-wrap {
  display: flex;
  gap: var(--space-4);
  align-items: flex-start;
}
.qr {
  width: 168px;
  height: 168px;
  object-fit: contain;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  flex: none;
}
.qr-fallback {
  flex: 1;
  min-width: 0;
}
.qr-code {
  display: block;
  margin-top: 6px;
  word-break: break-all;
  font-size: 11px;
  font-family: var(--font-mono);
  color: var(--ink-600);
  background: var(--bg-subtle);
  padding: 6px 8px;
  border-radius: 4px;
}
.qr-state {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-2);
}

.acts {
  display: flex;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

/* 危险开关：淡黄底 + 开关，比普通键值行多一层强调 */
.danger-switch {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-top: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
}
.danger-switch.is-on {
  background: var(--warning-bg);
  border-color: var(--border-warn);
}
.danger-switch__text {
  min-width: 0;
}
.danger-switch__text b {
  display: block;
  font-size: var(--text-xs);
  color: var(--ink-800);
  margin-bottom: 1px;
}
.danger-switch__text span {
  font-size: 11px;
  color: var(--ink-500);
  line-height: 1.6;
}

.note {
  margin-top: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  border: 1px solid var(--border);
  font-size: 11px;
  line-height: 1.8;
  color: var(--ink-500);
}
.note code {
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--ink-100);
  font-family: var(--font-mono);
  font-size: 10px;
}
.note b {
  color: var(--ink-700);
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
  line-height: 1.6;
}
.pill--ok {
  background: var(--success-bg);
  color: var(--success-dark);
}
.pill--warn {
  background: var(--warning-bg);
  color: var(--warning-dark);
}
.pill--bad {
  background: var(--danger-bg);
  color: var(--danger-dark);
}
.pill--mute {
  background: var(--ink-100);
  color: var(--ink-500);
}
.pill--brand {
  background: var(--brand-50);
  color: var(--brand-700);
}

.wxid {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.wxid__name {
  font-size: 11px;
  color: var(--ink-400);
}

.mono {
  font-family: var(--font-mono);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.copyable {
  cursor: pointer;
  word-break: break-all;
}
.copyable:hover {
  color: var(--brand-600);
  text-decoration: underline;
}
.dim {
  color: var(--ink-400);
}
.good {
  color: var(--success-dark);
}
.bad {
  color: var(--danger);
}
.tiny {
  font-size: 11px;
}
.muted {
  color: var(--ink-500);
}
.link {
  border: none;
  background: none;
  padding: 0;
  font-size: 11px;
  color: var(--brand-600);
  cursor: pointer;
}
.link:hover {
  text-decoration: underline;
}

/* 消息回放 */
.blank {
  padding: var(--space-6) 0;
  text-align: center;
  font-size: var(--text-xs);
  color: var(--ink-400);
}
.msg {
  margin-bottom: var(--space-3);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  max-width: 90%;
}
.msg--in {
  background: var(--bg-subtle);
  border: 1px solid var(--border);
}
.msg--out {
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  margin-left: auto;
}
.msg__hd {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: 4px;
}
.msg__who {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-600);
}
.msg__body {
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--ink-800);
  white-space: pre-wrap;
  word-break: break-word;
}

.dlg-tip {
  margin: 0;
  font-size: 11px;
  line-height: 1.75;
  color: var(--ink-500);
  padding: var(--space-2) var(--space-3);
  background: var(--bg-subtle);
  border-radius: var(--radius-sm);
}

@media (max-width: 1180px) {
  .cols {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
