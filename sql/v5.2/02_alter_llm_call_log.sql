-- ============================================================
-- v5.2 llm_call_log 补三个关联字段（已按三层身份模型统一）
--
-- 追溯链：(user_id, session_id) → user_chat_history.id → llm_call_log.chat_id
--   user_id    : 归属登录用户
--   session_id : 所属对话窗口
--   chat_id    : 这一轮的所有调用（user_chat_history.id，页面重放与汇总按它捞明细）
--   trace_id   : 本次请求（原有字段，保留，用于 join 链路追踪）
-- ============================================================

ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS user_id VARCHAR(64);
ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS session_id VARCHAR(64);
ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS chat_id BIGINT;

COMMENT ON COLUMN llm_call_log.user_id IS '归属用户 ID（user_account.id）';
COMMENT ON COLUMN llm_call_log.session_id IS '所属对话窗口 ID（如 session_001）';
COMMENT ON COLUMN llm_call_log.chat_id IS '所属聊天轮次 ID（user_chat_history.id），用于按轮重放与 token 汇总';

-- 按用户 + 窗口查调用链
CREATE INDEX IF NOT EXISTS idx_llm_call_log_user_session
    ON llm_call_log (user_id, session_id, created_at);

-- 按某一轮查调用明细（重放与 token 汇总）
CREATE INDEX IF NOT EXISTS idx_llm_call_log_chat_id
    ON llm_call_log (chat_id, id);
