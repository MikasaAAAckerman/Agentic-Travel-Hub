-- ============================================================
-- v5.4 llm_call_log 补齐并统一三层身份字段（幂等脚本）
--
-- 统一语义：
--   user_id    : 登录用户（原 session_id 列存的用户身份迁移至此）
--   session_id : 对话窗口 ID（默认回填 'session_001'）
--   chat_id    : 本轮对话 ID（user_chat_history.id，原 chat_history_id 重命名至此）
-- ============================================================

DO $$
BEGIN
    -- 1. 旧列 chat_history_id → chat_id
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'llm_call_log' AND column_name = 'chat_history_id'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'llm_call_log' AND column_name = 'chat_id'
    ) THEN
        ALTER TABLE llm_call_log RENAME COLUMN chat_history_id TO chat_id;
    END IF;

    -- 2. 旧列 session_id（曾混存 userId）→ user_id，再补出真正的窗口列 session_id
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'llm_call_log' AND column_name = 'session_id'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'llm_call_log' AND column_name = 'user_id'
    ) THEN
        ALTER TABLE llm_call_log RENAME COLUMN session_id TO user_id;
        ALTER TABLE llm_call_log ADD COLUMN session_id VARCHAR(64);
        UPDATE llm_call_log SET session_id = 'session_001' WHERE session_id IS NULL AND user_id IS NOT NULL;
    END IF;
END $$;

ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS user_id VARCHAR(64);
ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS session_id VARCHAR(64);
ALTER TABLE llm_call_log ADD COLUMN IF NOT EXISTS chat_id BIGINT;

COMMENT ON COLUMN llm_call_log.user_id IS '归属用户 ID（user_account.id）';
COMMENT ON COLUMN llm_call_log.session_id IS '所属对话窗口 ID（如 session_001）';
COMMENT ON COLUMN llm_call_log.chat_id IS '所属聊天轮次 ID（user_chat_history.id），用于按轮重放与 token 汇总';

DROP INDEX IF EXISTS idx_llm_call_log_session;
DROP INDEX IF EXISTS idx_llm_call_log_chat_history;

CREATE INDEX IF NOT EXISTS idx_llm_call_log_user_session
    ON llm_call_log (user_id, session_id, created_at);

CREATE INDEX IF NOT EXISTS idx_llm_call_log_chat_id
    ON llm_call_log (chat_id, id);
