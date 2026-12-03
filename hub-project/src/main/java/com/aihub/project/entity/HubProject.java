package com.aihub.project.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 项目注册。对应表 hub_project。
 *
 * <p>{@code localPath} 必须是 WSL 里的 Linux 绝对路径（如
 * {@code /home/wangchong/projects/mgiot-pms}）。Windows 映射路径
 * （{@code Z:\...}、{@code \\wsl.localhost\...}、{@code /mnt/c/...}）一律拒绝 ——
 * 它们在 9p 文件系统上权限语义不对、性能差，也跑不了 git worktree。
 * 校验在 {@link com.aihub.project.service.ProjectService} 里做，为了能说清原因。
 */
@Data
@TableName("hub_project")
public class HubProject {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 项目编号，如 PMS。任务命名与 Worktree 目录名都以它为基础，所以唯一。 */
    private String projectNo;

    private String name;

    private String description;

    /** JAVA_MAVEN / JAVA_GRADLE / NODE / PYTHON / HYBRID / OTHER */
    private String projectType;

    /** WSL 绝对路径。同路径只能注册一次，避免两个项目抢同一个工作副本。 */
    private String localPath;

    private String gitUrl;

    private String defaultBranch;

    /** 逗号分隔的技术栈简写，只用于展示与提示词，不参与逻辑判断。 */
    private String techStack;

    /** 执行环境契约：任务分配时注入 JAVA_HOME，可与 Hub 自身不同（Hub 21 / PMS 17）。 */
    private String jdkVersion;

    private String nodeVersion;

    /** 为空表示用 ~/.m2/settings.xml。 */
    private String mavenSettings;

    /** 为空时按 projectType 取默认值；项目有特殊 Profile 时以这里为准备。 */
    private String buildCommand;

    private String testCommand;

    /** 项目专属规则文件（AGENTS.md 之类），拼进 Agent 提示词。 */
    private String rulesFile;

    /** ACTIVE / ARCHIVED */
    private String status;

    /**
     * 负责这个项目的系统用户（sys_user.id）。NULL = 公共项目，所有人都能用。
     *
     * <p><b>为什么允许为空</b>：存量项目全是 NULL，升级后行为不变 ——
     * 所有人在项目中心里看到的还是原来那一行。比"升级时猜一个负责人"安全得多：
     * 猜错会让真正在用的人凭空丢掉项目，而这种错误不会报错，只会表现为
     * "我的项目怎么没了"。
     *
     * <p><b>谁能看见什么</b>：团队长看全部；普通成员看"自己负责的 + 公共的"。
     * 这个口径同时作用于项目中心页面和小明的项目清单提示词 —— 两处必须是
     * 同一套判断，否则会出现"页面上看不到、小明的提示词里却有"这种自相矛盾。
     */
    private Long ownerUserId;

    private Integer taskTotal;

    private Integer taskSuccess;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    public static final String TYPE_JAVA_MAVEN = "JAVA_MAVEN";
    public static final String TYPE_JAVA_GRADLE = "JAVA_GRADLE";
    public static final String TYPE_NODE = "NODE";
    public static final String TYPE_PYTHON = "PYTHON";
    public static final String TYPE_HYBRID = "HYBRID";
    public static final String TYPE_OTHER = "OTHER";
}
