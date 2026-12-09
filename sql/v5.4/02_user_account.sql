-- ============================================================
-- v5.4 阶段一：演示账号 + 登录令牌 + 存量历史语义迁移（幂等）
--
-- 1. 不做注册，不做密码加解密。password 明文仅限本地演示。
-- 2. 项目未引入 Redis。令牌落在 user_auth_token，logout 删除该行即可作废。
-- 3. 统一三层语义：
--    user_id    = 登录用户（user_account.id 十进制字符串）
--    session_id = 对话窗口（默认回填 'session_001'）
--    id         = 对话轮次（即 chat_id）
-- ============================================================

CREATE TABLE IF NOT EXISTS user_account (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username     VARCHAR(64)  NOT NULL UNIQUE,
    password     VARCHAR(64)  NOT NULL,
    display_name VARCHAR(64)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

COMMENT ON TABLE user_account IS '演示账号。密码明文，仅限本地，不是生产口令方案';
COMMENT ON COLUMN user_account.password IS '明文口令，仅限本地演示';

INSERT INTO user_account (username, password, display_name)
VALUES ('hongdou', '123456', '红豆'),
       ('yonghu', '123456', '默认用户')
ON CONFLICT (username) DO NOTHING;

CREATE TABLE IF NOT EXISTS user_auth_token (
    token      VARCHAR(64) PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES user_account (id),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_auth_token_user ON user_auth_token (user_id);

COMMENT ON TABLE user_auth_token IS '登录令牌。随机串，服务端可删除以注销';

-- 存量聊天记录与摘要升级为 (user_id, session_id)，并归到 yonghu（hongdou 保持空白验证越权）。
DO $$
DECLARE
    yonghu_id TEXT;
BEGIN
    SELECT id::text INTO yonghu_id FROM user_account WHERE username = 'yonghu';
    IF yonghu_id IS NULL THEN
        RAISE EXCEPTION 'user_account 中没有 yonghu，无法回填历史会话';
    END IF;

    IF to_regclass('public.user_chat_history') IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'user_chat_history' AND column_name = 'session_id'
        ) AND NOT EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'user_chat_history' AND column_name = 'user_id'
        ) THEN
            ALTER TABLE user_chat_history RENAME COLUMN session_id TO user_id;
            ALTER TABLE user_chat_history ADD COLUMN session_id VARCHAR(64) NOT NULL DEFAULT 'session_001';
            DROP INDEX IF EXISTS idx_history_session;
            DROP INDEX IF EXISTS idx_history_visible;
        END IF;

        ALTER TABLE user_chat_history ADD COLUMN IF NOT EXISTS session_id VARCHAR(64) NOT NULL DEFAULT 'session_001';

        UPDATE user_chat_history
        SET user_id = yonghu_id
        WHERE user_id NOT IN (SELECT id::text FROM user_account);

        CREATE INDEX IF NOT EXISTS idx_history_user_session
            ON user_chat_history (user_id, session_id, id);
        CREATE INDEX IF NOT EXISTS idx_history_visible
            ON user_chat_history (user_id, session_id, id)
            WHERE compacted_by IS NULL;

        COMMENT ON COLUMN user_chat_history.id IS '主键（本轮对话 ID，即 chat_id）';
        COMMENT ON COLUMN user_chat_history.user_id IS '归属用户，值为 user_account.id 的十进制字符串，不接受请求参数';
        COMMENT ON COLUMN user_chat_history.session_id IS '对话窗口 ID（左栏会话线程，默认 session_001）';
    END IF;

    IF to_regclass('public.user_chat_history_compact') IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'user_chat_history_compact' AND column_name = 'session_id'
        ) AND NOT EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'user_chat_history_compact' AND column_name = 'user_id'
        ) THEN
            ALTER TABLE user_chat_history_compact RENAME COLUMN session_id TO user_id;
            ALTER TABLE user_chat_history_compact ADD COLUMN session_id VARCHAR(64) NOT NULL DEFAULT 'session_001';
            DROP INDEX IF EXISTS idx_compact_session;
        END IF;

        ALTER TABLE user_chat_history_compact ADD COLUMN IF NOT EXISTS session_id VARCHAR(64) NOT NULL DEFAULT 'session_001';

        UPDATE user_chat_history_compact
        SET user_id = yonghu_id
        WHERE user_id NOT IN (SELECT id::text FROM user_account);

        CREATE INDEX IF NOT EXISTS idx_compact_user_session
            ON user_chat_history_compact (user_id, session_id, id);

        COMMENT ON COLUMN user_chat_history_compact.user_id IS '归属用户，值为 user_account.id';
        COMMENT ON COLUMN user_chat_history_compact.session_id IS '所属对话窗口 ID';
    END IF;
END $$;
