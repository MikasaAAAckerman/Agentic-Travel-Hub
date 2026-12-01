-- ============================================================
-- v5.4 llm_call_log 补齐会话与聊天记录关联字段（幂等脚本）
--
-- 问题背景：
--   LlmCallLogRepository 的 INSERT 与 sumTokensByChatHistoryId()
--   依赖 session_id 与 chat_history_id，但本地数据库仅执行了
--   v5.2/01_user_chat_history.sql，未执行 02_alter_llm_call_log.sql。
--
-- 追溯链：session_id → user_chat_history.id → llm_call_log.chat_history_id
--   session_id      : 会话级调用归属
--   chat_history_id : 单轮执行明细与 token 汇总关联键
-- ============================================================

ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS session_id VARCHAR(64);
ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS chat_history_id BIGINT;

COMMENT ON COLUMN llm_call_log.session_id IS '会话ID（现阶段等同用户ID）';
COMMENT ON COLUMN llm_call_log.chat_history_id IS '所属聊天记录ID（user_chat_history.id），用于按轮重放与 token 汇总';

-- 按会话查调用链
CREATE INDEX IF NOT EXISTS idx_llm_call_log_session
    ON llm_call_log (session_id, created_at);

-- 按某一轮查调用明细（重放与 token 汇总）
CREATE INDEX IF NOT EXISTS idx_llm_call_log_chat_history
    ON llm_call_log (chat_history_id, id);
