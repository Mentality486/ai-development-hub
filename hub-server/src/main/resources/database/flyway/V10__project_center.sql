-- =====================================================================
-- V10：项目管理中心
--
-- 对应需求"模块六 项目管理中心"与"模块七 WSL Native 执行引擎"。
--
-- 设计要点（都是被真实约束逼出来的）：
--
-- 1) 路径必须是 WSL Linux 路径。需求明令禁止 Z:\、\\wsl.localhost\...、
--    /mnt/c 这类 Windows 映射路径作为 Agent 的执行工作区 —— 它们在 9p 文件系统上
--    权限语义不对（文件全算 uid=1000）、性能差、也没法跑 git worktree。
--    校验放在应用层（ProjectService.assertWslPath）而不是数据库 CHECK，
--    因为要把"为什么不许"的话讲给人听，CHECK 只能给一个 ORA 式的报错。
--
-- 2) hub_project_config 单列而不是把配置塞进主表 JSON。
--    需求明令"不允许将所有数据简单塞入一个 JSON 字段"。这里用键值表：
--    每一项都能单独查、单独改、单独审计，加新配置项也不用改表结构。
--
-- 3) jdk_version / node_version 单列在主表而不是配置表。
--    因为它们是"执行环境契约"，任务分配时要读它们来选 Agent 和工作目录，
--    属于热路径上的强类型字段，不该淹没在键值对里。
-- =====================================================================

CREATE TABLE IF NOT EXISTS hub_project (
  id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  project_no    VARCHAR(32)  NOT NULL COMMENT '项目编号，如 PMS、ENERGY',
  name          VARCHAR(128) NOT NULL COMMENT '项目名称',
  description   TEXT             NULL COMMENT '项目描述',
  -- 类型用于筛选与默认构建策略：JAVA_MAVEN / JAVA_GRADLE / NODE / PYTHON / HYBRID / OTHER
  project_type  VARCHAR(24)  NOT NULL DEFAULT 'JAVA_MAVEN' COMMENT '项目类型',

  -- 本地工作副本路径。必须是 WSL Linux 绝对路径。
  local_path    VARCHAR(512) NOT NULL COMMENT 'WSL 绝对路径，如 /home/user/projects/mgiot-pms',
  git_url       VARCHAR(512)     NULL COMMENT 'Git 地址，可为空（纯本地目录）',
  default_branch VARCHAR(128) NOT NULL DEFAULT 'main' COMMENT '默认分支',

  -- 技术栈用逗号分隔的简写（java21,spring-boot3,mybatis-plus），
  -- 只用于展示与 Agent 提示词，不参与逻辑判断 —— 逻辑判断看下面三个强类型字段。
  tech_stack    VARCHAR(512)     NULL COMMENT '技术栈简写，逗号分隔',

  -- 执行环境契约。任务分配时按它注入 JAVA_HOME / nvm use。
  -- 允许与 Hub 自身的 JDK 不同：本项目里 Hub 跑 21，明景 PMS 跑 17。
  jdk_version   VARCHAR(32)      NULL COMMENT '如 17、21，为空表示用系统默认',
  node_version  VARCHAR(32)      NULL COMMENT '如 22，为空表示用系统默认',
  maven_settings VARCHAR(512)     NULL COMMENT '自定义 maven settings.xml 路径，为空用 ~/.m2/settings.xml',

  -- 构建/测试命令。为空时按 project_type 取默认值（见 ProjectService），
  -- 但项目有特殊 Profile 时以这里为准备（需求模块八明确要求）。
  build_command VARCHAR(512)     NULL COMMENT '如 mvn -DskipTests compile',
  test_command  VARCHAR(512)     NULL COMMENT '如 mvn test',

  -- 项目专属规则文件（AGENTS.md / CLAUDE.md 之类）。拼进 Agent 提示词。
  rules_file    VARCHAR(512)     NULL COMMENT '项目规则文件绝对路径',

  status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / ARCHIVED',
  -- 统计字段：让列表页不用每次去 count 任务表
  task_total    INT          NOT NULL DEFAULT 0 COMMENT '累计任务数',
  task_success  INT          NOT NULL DEFAULT 0 COMMENT '成功任务数',

  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  -- 编号唯一：任务命名、Worktree 目录名都以它为基础，重复会导致串项目
  UNIQUE KEY uk_project_no (project_no),
  -- 同一路径不能注册两次：否则两个项目抢同一个工作副本，改动互相污染
  UNIQUE KEY uk_project_path (local_path),
  KEY idx_project_status (status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目注册';

-- ---------------------------------------------------------------------
-- 项目配置项（键值）
--
-- 为什么要这张表而不是给主表加列：项目级配置是开放集合 —— 今天要"是否允许本地提交"，
-- 明天可能要"构建并行度"、"是否跳过 integration test"。用键值表加一项不需要 DDL。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_project_config (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  project_id  BIGINT       NOT NULL COMMENT 'hub_project.id',
  config_key  VARCHAR(64)  NOT NULL COMMENT '配置键，如 allow_local_commit',
  config_value VARCHAR(1024)    NULL COMMENT '配置值，统一按字符串存，读取时按 schema 转换',
  value_type  VARCHAR(16)  NOT NULL DEFAULT 'STRING' COMMENT 'BOOLEAN / INT / STRING / PATH',
  description VARCHAR(255)     NULL COMMENT '这项配置的用途说明，直接显示在页面上',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_project_config (project_id, config_key),
  KEY idx_project_config_pid (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目级键值配置';
