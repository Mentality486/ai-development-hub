package com.aihub.system.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 虚拟员工身份。
 *
 * <p>需求里反复强调的三件事，落在这个实体的字段设计上：
 * <ol>
 *   <li><b>微信真实账号 ≠ AI 虚拟员工</b>。{@code channelIdentity} 只记录"用哪个微信号对外
 *       说话"，是一个通信出口的属性；员工身份本身是 {@code employeeNo + name + position}。</li>
 *   <li><b>人格用 Markdown 文件管理</b>。三个 path 字段存绝对路径，不存内容 —— 文件是权威
 *       来源，人能改、能进 Git 看差异。</li>
 *   <li><b>总指挥自己的模型要能切</b>。{@code llmProvider + llmModel} 与 Agent 那套
 *       （{@code hub.model-relay}）完全独立。</li>
 * </ol>
 */
@Data
@TableName("hub_identity")
public class HubIdentity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 工号，如 AI-0001。唯一。 */
    private String employeeNo;

    /**
     * 归属的系统用户 id。{@code null} 表示「系统级兜底身份」。
     *
     * <p>V19 之前身份是全局单例，所有登录用户共用一个。需求要的是
     * 「每个账号有自己的 AI 总管，自己设它的职责、性格和规则」，所以身份必须挂到人。
     *
     * <p>保留可空是为了让兜底身份存在：微信消息的发送者如果没绑定任何系统账号，
     * 仍然需要有人来回话，这时用兜底身份，而不是拒绝服务。
     */
    private Long userId;

    /** 员工名称，如 小明。 */
    private String name;

    /** 职位，如 AI 研发总监。 */
    private String position;

    private String avatar;

    private String intro;

    /** 对外的微信标识。只是通信出口，不代表"微信号就是员工"。 */
    private String channelIdentity;

    private String profilePath;

    private String personalityPath;

    private String rulesPath;

    /** 当前使用的供应商，如 deepseek。 */
    private String llmProvider;

    /** 当前使用的模型 ID，如 deepseek-flash。 */
    private String llmModel;

    /** ACTIVE / INACTIVE */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
