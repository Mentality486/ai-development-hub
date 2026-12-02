-- V18: 用户与角色管理
-- 表结构在 V1 已建好，这里只补三件事：
--   1) 权限点种子数据（之前 sys_permission 一直是空表）
--   2) 内置角色的权限分配
--   3) 用户表补几个管理页要用的字段

-- 权限点：按模块分组，code 用 "模块:动作"。
-- 之所以现在就铺全，是因为角色授权页需要一个可勾选的完整清单 ——
-- 空表的话那个页面只能是空的，等于没做。
INSERT INTO sys_permission (code, name, type, parent_id, sort) VALUES
  ('dashboard:view',   '查看首页',        'MENU',   NULL, 10),
  ('agent:view',       '查看 Agent',      'MENU',   NULL, 20),
  ('agent:manage',     '管理 Agent',      'ACTION', NULL, 21),
  ('agent:execute',    '执行 Agent',      'ACTION', NULL, 22),
  ('task:view',        '查看任务',        'MENU',   NULL, 30),
  ('task:create',      '新建任务',        'ACTION', NULL, 31),
  ('task:operate',     '操作任务',        'ACTION', NULL, 32),
  ('project:view',     '查看项目',        'MENU',   NULL, 40),
  ('project:manage',   '管理项目',        'ACTION', NULL, 41),
  ('channel:view',     '查看微信连接',    'MENU',   NULL, 50),
  ('channel:manage',   '管理微信连接',    'ACTION', NULL, 51),
  ('approval:view',    '查看审批',        'MENU',   NULL, 60),
  ('approval:decide',  '审批操作',        'ACTION', NULL, 61),
  ('memory:view',      '查看记忆',        'MENU',   NULL, 70),
  ('memory:manage',    '管理记忆',        'ACTION', NULL, 71),
  ('monitor:view',     '查看监控',        'MENU',   NULL, 80),
  ('audit:view',       '查看操作日志',    'MENU',   NULL, 90),
  ('setting:view',     '查看调度规则',    'MENU',   NULL, 100),
  ('setting:manage',   '修改调度规则',    'ACTION', NULL, 101),
  ('identity:view',    '查看 AI 身份',    'MENU',   NULL, 110),
  ('identity:manage',  '管理 AI 身份',    'ACTION', NULL, 111),
  ('user:view',        '查看用户',        'MENU',   NULL, 120),
  ('user:manage',      '管理用户与角色',  'ACTION', NULL, 121)
ON DUPLICATE KEY UPDATE name = VALUES(name), type = VALUES(type), sort = VALUES(sort);

-- ADMIN 拿全部
INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p WHERE r.code = 'ADMIN'
ON DUPLICATE KEY UPDATE role_id = role_id;

-- OPERATOR 拿除用户管理外的全部（能干活，但改不了谁能登录）
INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p
WHERE r.code = 'OPERATOR' AND p.code NOT IN ('user:view', 'user:manage')
ON DUPLICATE KEY UPDATE role_id = role_id;

-- VIEWER 只拿所有 :view
INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p
WHERE r.code = 'VIEWER' AND p.code LIKE '%:view'
ON DUPLICATE KEY UPDATE role_id = role_id;

-- sys_user 补两列：
--   must_change_password 首次登录（或管理员重置后）强制改密
--   remark 管理员写的备注，比如"这是谁的号"
-- MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，用 INFORMATION_SCHEMA 条件执行。
SET @ddl = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'must_change_password') = 0,
  'ALTER TABLE sys_user ADD COLUMN must_change_password TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''下次登录必须改密''',
  'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'remark') = 0,
  'ALTER TABLE sys_user ADD COLUMN remark VARCHAR(255) DEFAULT NULL COMMENT ''备注''',
  'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
