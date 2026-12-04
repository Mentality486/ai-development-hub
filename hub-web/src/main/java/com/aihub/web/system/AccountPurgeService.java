package com.aihub.web.system;

import com.aihub.channel.mapper.ChannelSessionMapper;
import com.aihub.channel.mapper.ChannelUserMapper;
import com.aihub.channel.mapper.HubChannelMapper;
import com.aihub.memory.mapper.MemoryMapper;
import com.aihub.project.mapper.HubProjectMapper;
import com.aihub.system.identity.IdentityService;
import com.aihub.system.mapper.ConversationMapper;
import com.aihub.system.mapper.LlmProviderMapper;
import com.aihub.system.user.UserService;
import com.aihub.task.mapper.HubTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 删账号时把这个人的所有痕迹收拾干净。
 *
 * <p><b>为什么需要这个类</b>：{@code UserService.delete} 只清 {@code sys_user}
 * 与 {@code sys_user_role} —— 那是"账号"本身。而这个人在别处留下了一堆
 * 指向 {@code user_id} 的裸外部键（本项目一贯不加外键，理由见 V19 / V23 的注释：
 * 微信账号与系统账号是两件事、项目是资产账号是账号）。加外键能自动级联，
 * 但那会把"删一个人"变成"连带删掉他负责的资产"，语义上更糟。
 *
 * <p>于是清理责任落在删账号这一条路径上，而它必须<b>一处写全</b>：
 * 漏掉哪张表，症状都是"看起来正常"——
 * <ul>
 *   <li>漏 {@code hub_channel.owner_user_id}：那条微信谁也认领不了，只能改库</li>
 *   <li>漏 {@code hub_project.owner_user_id}：项目对所有人消失（列表条件是
 *       {@code owner = 我 OR IS NULL}，指向幽灵账号两条都不满足），但库还在、目录还在</li>
 *   <li>漏 {@code hub_task.user_id}：任务同上，而且它可能还在队列里跑</li>
 *   <li>漏 {@code hub_memory}：<b>最隐蔽的一条</b>——{@code scope_key} 存的是登录名，
 *       新建一个同名账号就会读到前任的偏好和项目细节</li>
 *   <li>漏 {@code hub_identity} + 人格目录：白占一份磁盘，界面上再也删不掉</li>
 * </ul>
 *
 * <p><b>为什么放在 hub-web 而不是 UserService</b>：{@code hub-system} 不依赖
 * {@code hub-channel} / {@code hub-project} / {@code hub-task} / {@code hub-memory}
 * （依赖方向是反过来），在服务层调会成环。这也是现有代码已经在控制器里
 * 调 {@code channelUserMapper.unbindUser} 的先例。
 *
 * <p><b>为什么事务只包住库、不包住文件</b>：删目录没法回滚。目录先删、
 * 事务后回滚的话，库里那条身份又回来了，指向一个不存在的目录 ——
 * 下次登录读不到人格文件，会用内置兜底人格静默顶上。所以文件清理
 * 交给 {@link #purgeFiles} 在事务提交之后做，由调用方按顺序调两次。
 */
@Slf4j
@Service
public class AccountPurgeService {

    private final UserService userService;
    private final IdentityService identityService;
    private final ChannelUserMapper channelUserMapper;
    private final HubChannelMapper channelMapper;
    private final ChannelSessionMapper channelSessionMapper;
    private final HubProjectMapper projectMapper;
    private final HubTaskMapper taskMapper;
    private final ConversationMapper conversationMapper;
    private final MemoryMapper memoryMapper;
    private final LlmProviderMapper providerMapper;

    public AccountPurgeService(UserService userService,
                               IdentityService identityService,
                               ChannelUserMapper channelUserMapper,
                               HubChannelMapper channelMapper,
                               ChannelSessionMapper channelSessionMapper,
                               HubProjectMapper projectMapper,
                               HubTaskMapper taskMapper,
                               ConversationMapper conversationMapper,
                               MemoryMapper memoryMapper,
                               LlmProviderMapper providerMapper) {
        this.userService = userService;
        this.identityService = identityService;
        this.channelUserMapper = channelUserMapper;
        this.channelMapper = channelMapper;
        this.channelSessionMapper = channelSessionMapper;
        this.projectMapper = projectMapper;
        this.taskMapper = taskMapper;
        this.conversationMapper = conversationMapper;
        this.memoryMapper = memoryMapper;
        this.providerMapper = providerMapper;
    }

    /**
     * 删除账号及其全部关联数据（库）。
     *
     * <p>顺序有讲究：<b>先解绑外部引用、再删账号</b>。反过来的话，
     * 中间任何一步失败都会留下"账号已删、外部还指着他"的状态，
     * 而那个状态最难修 —— 没有账号可查，只能凭日志里的 id 手工改库。
     *
     * <p>{@code userService.delete} 自己带 {@code @Transactional} 但这不冲突：
     * Spring 的 REQUIRED 传播会加入外层事务，整体一起提交或一起回滚。
     *
     * <p><b>先取 username 再动手</b>：记忆的 {@code scope_key} 存的是登录名不是 id，
     * 而账号删掉之后 {@code detail} 就查不到名字了。
     *
     * @param userId   要删的账号
     * @param operator 操作人（用于"不能删自己""不能删最后一个管理员"的判断）
     * @return 各处的清理条数，给审计日志用
     */
    @Transactional
    public Map<String, Object> purge(Long userId, Long operator) {
        Map<String, Object> view = userService.detail(userId);
        Object nameObj = view.get("username");
        String username = nameObj == null ? null : String.valueOf(nameObj);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("username", username);

        // ① 微信白名单：解绑（不是删记录）。那条微信还在，人还在用。
        r.put("channelUsers", channelUserMapper.unbindUser(userId));
        // ② 渠道归属：退回无主。不能顺手停用 —— 机器人还连着。
        r.put("channels", channelMapper.detachOwner(userId));
        // ③ 渠道会话：摘掉归属，历史消息保留（既成事实）
        r.put("channelSessions", channelSessionMapper.detachUser(userId));
        // ④ 项目：退回公共项目（V23 定义的 NULL = 全员可见）
        r.put("projects", projectMapper.detachOwner(userId));
        // ⑤ 任务：改成发起人不详。不删 —— 它改过代码、开过分支，要留痕
        r.put("tasks", taskMapper.detachUser(userId));
        // ⑥ 对话：真删。会话键带 web:<userId>: 前缀，没那个账号就永远取不出来
        r.put("conversationMessages", conversationMapper.deleteMessagesOfUser(userId));
        r.put("conversations", conversationMapper.deleteByUser(userId));
        // ⑦ 个人记忆：真删。再隐秘不过的信息泄露通道 —— 见类注释
        if (username != null && !username.isBlank()) {
            r.put("memories", memoryMapper.deleteUserScoped(username));
        }
        // ⑧ AI 身份：删库记录（文件在事务外删）
        r.put("identities", identityService.deleteIdentityRecord(userId));
        // ⑨ 接入点：退回团队公用。不删 —— 那行可能还挂着别人在用的模型配置，
        //    删掉会让正在用它的 AI 总管下次说话直接失败；退回公用至少还能用，
        //    团队长在页面上看得见、能接手或删掉。
        r.put("providers", providerMapper.detachOwner(userId));

        // ⑩ 账号本身（含"不能删自己""不能删最后一个管理员"的保护）
        userService.delete(userId, operator);

        log.info("已清理账号关联数据：用户={}（id={}）{}", username, userId, r);
        return r;
    }

    /**
     * 删人格文件目录。必须在 {@link #purge} 返回之后调（那时事务已提交）。
     *
     * @return 目录路径；没建过返回 null
     */
    public Path purgeFiles(Long userId) {
        return identityService.purgeIdentityFiles(userId);
    }
}
