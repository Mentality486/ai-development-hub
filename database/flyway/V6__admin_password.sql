-- 把内置管理员密码改为 admin123。
--
-- 为什么单独开一个迁移，而不是直接改 V1：
-- V1 已经在数据库里执行过，Flyway 会校验它的 checksum。改历史脚本会导致
-- 启动时报 "Migration checksum mismatch"，必须手工 repair 才能恢复。
-- 所以密码变更走新版本，V1 保持原样。
--
-- 注意：这条迁移只影响 admin 一个账号，且只在密码仍是旧值时生效
-- （见 WHERE 条件），避免把用户自己改过的密码重新覆盖回去。
--
-- BCrypt 明文对应关系：admin123
-- 该 hash 由 BCryptPasswordEncoder(默认强度 10) 生成，实测 matches("admin123") = true

UPDATE sys_user
SET password_hash = '$2a$10$cdbt3WAywmjwpf7Ne/3a8eFwsitNN9ivAi7OyTAEkDUQrWbDRZAR2',
    updated_at = NOW(3)
WHERE username = 'admin'
  AND password_hash = '$2b$10$sa4TkYIy0VsjOMD25ZTU2OwFVm7GyX8MqsUbpVjAJiGeyfkUeqQDu';
