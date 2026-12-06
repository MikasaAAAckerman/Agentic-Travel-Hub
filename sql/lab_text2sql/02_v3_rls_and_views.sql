-- =========================================================================
-- v3 安全加固脚本（在 lab_text2sql 库执行）：
--   1. 创建受限只读非超管账号 lab_v3_reader（Postgres 超管会绕过 RLS，必须用非超管！）
--   2. 在底层物理表 crm_account / crm_contract 启用并强制执行 PostgreSQL 原生 RLS
--   3. 建立只读脱敏安全视图（security_invoker = true），物理剔除 email、脱敏 mobile，并补全列注释供动态 Schema 读取
-- =========================================================================

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lab_v3_reader') THEN
        CREATE ROLE lab_v3_reader WITH LOGIN PASSWORD 'lab_v3_readonly' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT;
    END IF;
END
$$;

-- 1. 启用并强制底层表 RLS（即使表 Owner 也会受约束）
ALTER TABLE crm_account ENABLE ROW LEVEL SECURITY;
ALTER TABLE crm_account FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_crm_account_creator_isolation ON crm_account;
CREATE POLICY p_crm_account_creator_isolation ON crm_account
    FOR SELECT
    USING (creator_id = current_setting('app.current_user_id', true));

ALTER TABLE crm_contract ENABLE ROW LEVEL SECURITY;
ALTER TABLE crm_contract FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_crm_contract_creator_isolation ON crm_contract;
CREATE POLICY p_crm_contract_creator_isolation ON crm_contract
    FOR SELECT
    USING (creator_id = current_setting('app.current_user_id', true));

-- 2. 建立只读安全视图（PostgreSQL 16 security_invoker=true 确保以调用方 lab_v3_reader 身份触发底层表 RLS）
DROP VIEW IF EXISTS v_crm_contract_safe;
DROP VIEW IF EXISTS v_crm_account_safe;

CREATE VIEW v_crm_account_safe
WITH (security_invoker = true) AS
SELECT
    id,
    creator_id,
    company_name,
    industry,
    city,
    CASE
        WHEN length(mobile) >= 7 THEN left(mobile, 3) || '****' || right(mobile, 4)
        ELSE '***'
    END AS masked_mobile,
    paid_amount,
    last_paid_at,
    created_at
FROM crm_account;

CREATE VIEW v_crm_contract_safe
WITH (security_invoker = true) AS
SELECT
    id,
    creator_id,
    account_id,
    contract_no,
    title,
    amount_wan,
    signed_at,
    status
FROM crm_contract;

-- 3. 视图与列注释（供 v3 Java 服务动态从 information_schema + pg_description 拉取，改视图即自动同步 Prompt）
COMMENT ON VIEW v_crm_account_safe IS '客户只读安全视图（已剔除 email 并对手机号脱敏，受 RLS 行权限隔离）';
COMMENT ON COLUMN v_crm_account_safe.id IS '客户主键 ID（关联 v_crm_contract_safe.account_id）';
COMMENT ON COLUMN v_crm_account_safe.creator_id IS '数据归属人 ID（由系统 RLS 与 AST 自动隔离）';
COMMENT ON COLUMN v_crm_account_safe.company_name IS '客户公司全称';
COMMENT ON COLUMN v_crm_account_safe.industry IS '所属行业（如 人工智能、智能制造、跨境电商、智慧物流、新材料）';
COMMENT ON COLUMN v_crm_account_safe.city IS '所在城市（如 广州、深圳、佛山）';
COMMENT ON COLUMN v_crm_account_safe.masked_mobile IS '已脱敏联系电话（禁止用于精确筛选）';
COMMENT ON COLUMN v_crm_account_safe.paid_amount IS '历史累计支付金额（单位：元）';
COMMENT ON COLUMN v_crm_account_safe.last_paid_at IS '最近一次支付日期（YYYY-MM-DD）';
COMMENT ON COLUMN v_crm_account_safe.created_at IS '客户创建日期（YYYY-MM-DD）';

COMMENT ON VIEW v_crm_contract_safe IS '合同只读安全视图（通过 account_id 关联 v_crm_account_safe.id，受 RLS 行权限隔离）';
COMMENT ON COLUMN v_crm_contract_safe.id IS '合同主键 ID';
COMMENT ON COLUMN v_crm_contract_safe.creator_id IS '合同归属人 ID（由系统 RLS 与 AST 自动隔离）';
COMMENT ON COLUMN v_crm_contract_safe.account_id IS '关联客户 ID（外键关联 v_crm_account_safe.id）';
COMMENT ON COLUMN v_crm_contract_safe.contract_no IS '合同编号';
COMMENT ON COLUMN v_crm_contract_safe.title IS '合同名称/标的';
COMMENT ON COLUMN v_crm_contract_safe.amount_wan IS '合同金额（单位：万元，例如 100 表示 100 万元）';
COMMENT ON COLUMN v_crm_contract_safe.signed_at IS '合同签约日期（YYYY-MM-DD）';
COMMENT ON COLUMN v_crm_contract_safe.status IS '合同状态（如 SIGNED）';

-- 4. 最小权限授权给只读账号 lab_v3_reader
GRANT CONNECT ON DATABASE lab_text2sql TO lab_v3_reader;
GRANT USAGE ON SCHEMA public TO lab_v3_reader;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM lab_v3_reader;
GRANT SELECT ON crm_account, crm_contract, v_crm_account_safe, v_crm_contract_safe TO lab_v3_reader;
