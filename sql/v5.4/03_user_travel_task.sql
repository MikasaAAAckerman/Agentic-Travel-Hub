-- ============================================================
-- v5.4 阶段二：行程清单（已按三层身份模型大洗牌并重建）
--
-- 三层语义：
--   user_id    : 登录用户（user_account.id 十进制字符串）
--   session_id : 对话窗口（左栏会话线程，默认 session_001，窗口间严格隔离）
--   chat_id    : 产生该任务的那一轮对话 ID（user_chat_history.id，同窗口内递增）
--
-- 用超级用户执行（要建只读角色）。
-- 表 owner 改为应用账号 travel，FORCE RLS 让 owner 也受策略约束。
-- 模型只能查 v_travel_task_detail_safe。物理表不授权给只读角色以外的查询入口。
-- ============================================================

DROP VIEW IF EXISTS v_travel_task_detail_safe;
DROP TABLE IF EXISTS user_travel_task_detail;
DROP TABLE IF EXISTS user_travel_task;

CREATE TABLE user_travel_task (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id      VARCHAR(64)  NOT NULL,
    session_id   VARCHAR(64)  NOT NULL,
    chat_id      BIGINT,
    trace_id     VARCHAR(64),
    seq          INT          NOT NULL,
    destination  VARCHAR(128) NOT NULL,
    planned_date VARCHAR(64),
    status       VARCHAR(16)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_travel_task_status CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'VISITED'))
);

CREATE INDEX idx_travel_task_owner
    ON user_travel_task (user_id, session_id, status, seq);

CREATE INDEX idx_travel_task_chat
    ON user_travel_task (user_id, session_id, chat_id);

COMMENT ON TABLE user_travel_task IS '当前聊天窗口的行程项。user_id 是 user_account.id，session_id 是窗口，chat_id 是轮次';
COMMENT ON COLUMN user_travel_task.user_id IS '归属用户，服务端写入，不接受模型传参';
COMMENT ON COLUMN user_travel_task.session_id IS '归属对话窗口（如 session_001，窗口间隔离）';
COMMENT ON COLUMN user_travel_task.chat_id IS '产生这条记录的对话轮次 ID（user_chat_history.id，用于同窗口内 chat_id < 当前轮 回溯）';
COMMENT ON COLUMN user_travel_task.status IS 'PENDING 待接受 / ACCEPTED 计划去 / REJECTED 不去 / VISITED 已去过';

CREATE TABLE user_travel_task_detail (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id        BIGINT       NOT NULL REFERENCES user_travel_task (id) ON DELETE CASCADE,
    poi_name       VARCHAR(128) NOT NULL,
    detail_summary TEXT,
    raw_source     VARCHAR(64),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_travel_task_detail_task
    ON user_travel_task_detail (task_id, id);

COMMENT ON TABLE user_travel_task_detail IS '行程子项。故意不冗余 user_id / session_id / chat_id，隔离走父表';

CREATE VIEW v_travel_task_detail_safe
WITH (security_invoker = true) AS
SELECT
    t.id,
    t.user_id,
    t.session_id,
    t.chat_id,
    t.seq,
    t.destination,
    t.planned_date,
    t.status,
    COALESCE(
        string_agg(d.poi_name || COALESCE('：' || NULLIF(d.detail_summary, ''), ''), E'\n' ORDER BY d.id),
        ''
    ) AS detail_text,
    t.created_at,
    t.updated_at
FROM user_travel_task t
LEFT JOIN user_travel_task_detail d ON d.task_id = t.id
GROUP BY t.id;

COMMENT ON VIEW v_travel_task_detail_safe IS '一行一个行程项，detail 聚合成文本。暴露 chat_id 与创建更新时间，没有子项的任务也会出现';

ALTER TABLE user_travel_task ENABLE ROW LEVEL SECURITY;
ALTER TABLE user_travel_task FORCE ROW LEVEL SECURITY;
ALTER TABLE user_travel_task_detail ENABLE ROW LEVEL SECURITY;
ALTER TABLE user_travel_task_detail FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_travel_task_owner ON user_travel_task;
CREATE POLICY p_travel_task_owner ON user_travel_task
    FOR ALL
    USING (
        user_id = current_setting('app.current_user_id', true)
        AND session_id = current_setting('app.current_session_id', true)
    )
    WITH CHECK (
        user_id = current_setting('app.current_user_id', true)
        AND session_id = current_setting('app.current_session_id', true)
    );

DROP POLICY IF EXISTS p_travel_task_detail_owner ON user_travel_task_detail;
CREATE POLICY p_travel_task_detail_owner ON user_travel_task_detail
    FOR ALL
    USING (
        EXISTS (
            SELECT 1
            FROM user_travel_task t
            WHERE t.id = user_travel_task_detail.task_id
              AND t.user_id = current_setting('app.current_user_id', true)
              AND t.session_id = current_setting('app.current_session_id', true)
        )
    )
    WITH CHECK (
        EXISTS (
            SELECT 1
            FROM user_travel_task t
            WHERE t.id = user_travel_task_detail.task_id
              AND t.user_id = current_setting('app.current_user_id', true)
              AND t.session_id = current_setting('app.current_session_id', true)
        )
    );

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'travel') THEN
        RAISE EXCEPTION '没有应用角色 travel，请先用现有库的账号执行，或改脚本里的属主';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'travel_task_reader') THEN
        CREATE ROLE travel_task_reader WITH LOGIN PASSWORD 'travel_task_reader'
            NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'travel_task_writer') THEN
        CREATE ROLE travel_task_writer WITH LOGIN PASSWORD 'travel_task_writer'
            NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

ALTER TABLE user_travel_task OWNER TO travel;
ALTER TABLE user_travel_task_detail OWNER TO travel;
ALTER VIEW v_travel_task_detail_safe OWNER TO travel;

GRANT CONNECT ON DATABASE travel_hub TO travel_task_reader, travel_task_writer;
GRANT USAGE ON SCHEMA public TO travel_task_reader, travel_task_writer;
GRANT SELECT ON user_travel_task, user_travel_task_detail, v_travel_task_detail_safe TO travel_task_reader;
GRANT SELECT, INSERT, UPDATE, DELETE ON user_travel_task, user_travel_task_detail TO travel_task_writer;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO travel_task_writer;
