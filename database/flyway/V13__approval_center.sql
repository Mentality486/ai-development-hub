-- =====================================================================
-- V13：审批中心
--
-- 兑现 PermissionPolicy 注释里那句承诺：
--   "危险命令一律拒绝并留痕，等第七阶段接入审批中心后再改成'挂起等人批'"
--
-- 为什么要从"代码级一律拒绝"升级成"挂起等人批"：
-- 现在的做法遇到 git push 这类命令会直接回 cancelled，Agent 只能放弃。
-- 但有些操作人就是想做的（比如任务完成后允许 push 到自己的分支），
-- 一律拒绝等于逼人绕开系统。正确做法是挂起、通知、等人点同意。
--
-- 设计要点：
--
-- 1) 申请表与"审批动作"分开存
--    hub_approval 存一次请求的全貌；hub_approval_action 存每一次点击
--    （谁批的、什么时候、批还是拒、附言）。合并成一张表的话，
--    "改主意"就无处记录，而审批是有法律意义的事，改主意也必须留痕。
--
-- 2) 用 dedup_key 做幂等
--    同一次执行里同一条危险命令可能被 Agent 反复请求（它重试时）。
--    没有幂等键会生成一堆重复审批单，人点不过来。
--
-- 3) 超时必须有明确终态，不能永远挂着
--    挂起的任务会一直占着 Agent 会话，不设超时就把执行队列堵死了。
-- =====================================================================

CREATE TABLE IF NOT EXISTS hub_approval (
  id            BIGINT       NOT NULL AUTO_INCREMENT,
  approval_no   VARCHAR(32)  NOT NULL COMMENT '审批单号，如 APR-10001',

  -- 关联对象。至少有一个：可能是任务里的危险命令，也可能是独立的手工申请。
  task_id       BIGINT           NULL COMMENT 'hub_task.id，可空',
  task_no       VARCHAR(32)      NULL COMMENT '任务号快照，便于不 join 就能显示',
  run_id        BIGINT           NULL COMMENT 'agent_run.id，可空（能定位到具体哪次执行）',
  project_id    BIGINT           NULL COMMENT 'hub_project.id，可空',

  -- 申请内容
  -- 类型：DANGEROUS_COMMAND / PUSH / MERGE_MAIN / DEPLOY / DB_WRITE / FILE_DELETE / OTHER
  request_type  VARCHAR(32)  NOT NULL COMMENT '申请类型',
  title         VARCHAR(255) NOT NULL COMMENT '一句话说明要做什么',
  detail        TEXT             NULL COMMENT '完整内容：命令原文、diff、SQL 等',
  -- 风险等级：LOW / MEDIUM / HIGH / CRITICAL。高风险要在微信里二次确认。
  risk_level    VARCHAR(16)  NOT NULL DEFAULT 'MEDIUM',
  -- 命中的规则。有它才能回答"为什么这条要审批"。
  matched_rule  VARCHAR(255)     NULL COMMENT '命中的危险规则片段',

  -- 谁申请的：AGENT（Agent 执行中触发）或 USER（人工提交）
  requester_type VARCHAR(16) NOT NULL DEFAULT 'AGENT',
  requester     VARCHAR(128)     NULL COMMENT '发起方：agent_key 或用户名',

  -- 状态机：PENDING → APPROVED / REJECTED / EXPIRED / CANCELLED
  -- 只有 PENDING 才算"等人处理"，其余都是终态。
  status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
  -- 幂等键：同一次执行里同一条命令只生成一张单
  dedup_key     VARCHAR(255)     NULL COMMENT '去重键',

  -- 超时时间。到点自动 EXPIRED，避免挂起的任务把执行队列堵死。
  expire_at     DATETIME(3)      NULL,
  -- 决策结果快照（谁批的写在 action 表，这里留最终结论便于列表展示）
  decided_by    VARCHAR(64)      NULL,
  decided_at    DATETIME(3)      NULL,
  decision_note VARCHAR(512)     NULL COMMENT '审批附言',

  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_approval_no (approval_no),
  -- 幂等键唯一：数据库层面挡住重复单，不靠应用层先查后插
  UNIQUE KEY uk_approval_dedup (dedup_key),
  KEY idx_approval_status (status, created_at),
  KEY idx_approval_task (task_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='审批单';

-- ---------------------------------------------------------------------
-- 审批动作流水
--
-- 一次审批可能被多次操作：先批了、后来撤销、再驳回。
-- 每次都记一行，永远不覆盖 —— 审计要的是完整轨迹，不是最终状态。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS hub_approval_action (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  approval_id BIGINT       NOT NULL COMMENT 'hub_approval.id',
  -- APPROVE / REJECT / EXPIRE / CANCEL
  action      VARCHAR(16)  NOT NULL,
  operator    VARCHAR(64)      NULL COMMENT '操作人；系统自动动作为 SYSTEM',
  note        VARCHAR(512)     NULL COMMENT '附言',
  -- 动作发生时的状态快照，便于回放"当时是从什么状态变成什么状态"
  from_status VARCHAR(16)      NULL,
  to_status   VARCHAR(16)      NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_approval_action (approval_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='审批动作流水';
