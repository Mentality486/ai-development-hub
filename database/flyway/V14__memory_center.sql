-- ============================================================================
-- V14 记忆中心
--
-- 需求把记忆分成五层：用户 / 项目 / Agent / 任务 / 系统。
-- 这里用一张表 + scope 区分，而不是五张表 —— 五层的字段完全一样
-- （都是「一句话知识 + 标签 + 权重」），拆成五张表会让「跨层检索」
-- 变成五次 UNION，且新增一层就要改一次表结构。
--
-- 第一阶段用 MySQL 存结构化字段 + Markdown 镜像给人看（需求：Markdown + MySQL）。
-- 后期接向量库时，这张表就是 embedding 的元数据源，不用推倒重来。
-- ============================================================================

CREATE TABLE IF NOT EXISTS `hub_memory` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  `scope`         VARCHAR(16)  NOT NULL COMMENT 'USER / PROJECT / AGENT / TASK / SYSTEM',
  `scope_key`     VARCHAR(128) NOT NULL DEFAULT '' COMMENT '归属键：user id / project id / agent_key / task_no；SYSTEM 用 global',
  `title`         VARCHAR(200) NOT NULL COMMENT '一句话标题，注入 prompt 时用它当条目名',
  `content`       TEXT         NOT NULL COMMENT '记忆正文',
  `tags`          VARCHAR(255) DEFAULT NULL COMMENT '逗号分隔关键词，供检索',
  `source`        VARCHAR(16)  NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL / AGENT / CHANNEL / IMPORT',
  `importance`    TINYINT      NOT NULL DEFAULT 3 COMMENT '1-5，注入时按它排序并截断',
  `status`        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / ARCHIVED',
  `hit_count`     INT          NOT NULL DEFAULT 0 COMMENT '被注入过多少次，用来发现「从没用上」的记忆',
  `last_hit_at`   DATETIME     DEFAULT NULL,
  `created_by`    VARCHAR(64)  DEFAULT NULL COMMENT '操作人用户名或 agent_key',
  `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  -- 按层取记忆是最常见的查询（拼 prompt、列表页），走这个联合索引
  KEY `idx_scope` (`scope`, `scope_key`, `status`),
  -- 检索页按重要度和时间排
  KEY `idx_importance` (`importance`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='长期记忆。五层用 scope 区分；DB 是唯一真源，Markdown 只是可读镜像';
