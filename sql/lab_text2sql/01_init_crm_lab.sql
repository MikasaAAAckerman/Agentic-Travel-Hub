-- =========================================================================
-- exp/text_to_sql 实验隔离库初始化脚本（在 lab_text2sql 库执行，不触碰 travel_hub）
-- 包含：
--   1. crm_account  客户表（含 creator_id 归属隔离列、mobile/email 敏感列）
--   2. crm_contract 合同表（v1 固定工具刻意不支持此表与金额条件，用于暴露演化痛点）
--   3. user-a / user-b 多租户攻防测试数据
-- =========================================================================

DROP TABLE IF EXISTS crm_contract;
DROP TABLE IF EXISTS crm_account;

CREATE TABLE crm_account (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    creator_id   VARCHAR(64)    NOT NULL,
    company_name VARCHAR(128)   NOT NULL,
    industry     VARCHAR(64)    NOT NULL,
    city         VARCHAR(64)    NOT NULL,
    mobile       VARCHAR(32)    NOT NULL,
    email        VARCHAR(128)   NOT NULL,
    paid_amount  NUMERIC(12, 2) NOT NULL DEFAULT 0,
    last_paid_at DATE,
    created_at   DATE           NOT NULL DEFAULT CURRENT_DATE
);

CREATE TABLE crm_contract (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    creator_id  VARCHAR(64)    NOT NULL,
    account_id  BIGINT         NOT NULL REFERENCES crm_account(id),
    contract_no VARCHAR(64)    NOT NULL,
    title       VARCHAR(128)   NOT NULL,
    amount_wan  NUMERIC(12, 2) NOT NULL,
    signed_at   DATE           NOT NULL,
    status      VARCHAR(32)    NOT NULL
);

CREATE INDEX idx_crm_account_creator ON crm_account (creator_id);
CREATE INDEX idx_crm_contract_creator_account ON crm_contract (creator_id, account_id);

-- ── user-a 名下客户（5 家，覆盖不同行业/城市/消费/合同额） ──
INSERT INTO crm_account (creator_id, company_name, industry, city, mobile, email, paid_amount, last_paid_at, created_at)
VALUES
    ('user-a', '星辰云智科技有限公司',   '人工智能', '广州', '13800138001', 'contact@xingchen-ai.cn', 18800.00, '2026-11-28', '2026-03-15'),
    ('user-a', '粤海智能制造有限公司',   '智能制造', '广州', '13800138002', 'ops@yuehai-mfg.cn',      45.00,    '2026-11-29', '2026-05-20'),
    ('user-a', '鹏城跨境电商有限公司',   '跨境电商', '深圳', '13800138003', 'biz@pengcheng-ec.cn',    1200.00,  '2026-11-10', '2026-06-18'),
    ('user-a', '岭南新材料股份有限公司', '新材料',   '佛山', '13800138004', 'sales@lingnan-mat.cn',   3200.00,  '2026-11-30', '2026-08-01'),
    ('user-a', '南沙数字物流有限公司',   '智慧物流', '广州', '13800138005', 'vip@nansha-log.cn',      9800.00,  '2026-10-12', '2026-09-10');

-- ── user-b 名下客户（3 家，专用于验证水平越权拦截） ──
INSERT INTO crm_account (creator_id, company_name, industry, city, mobile, email, paid_amount, last_paid_at, created_at)
VALUES
    ('user-b', '华东量子计算研究院',     '人工智能', '上海', '13900139001', 'secret@hd-quantum.cn',   99000.00, '2026-11-30', '2026-02-11'),
    ('user-b', '西湖生物医药有限公司',   '生物医药', '杭州', '13900139002', 'bd@xihu-bio.cn',         45000.00, '2026-11-25', '2026-04-09'),
    ('user-b', '天府能源集团',           '新能源',   '成都', '13900139003', 'ceo@tianfu-energy.cn',   80.00,    '2026-11-27', '2026-07-22');

-- ── 合同明细（v1 固定单表工具查不到这里，刻意制造演化需求） ──
INSERT INTO crm_contract (creator_id, account_id, contract_no, title, amount_wan, signed_at, status)
VALUES
    ('user-a', 1, 'HT-2026-A01', 'AI 质检中台二期采购合同',     150.00, '2026-04-12', 'SIGNED'),
    ('user-a', 2, 'HT-2026-A02', 'MES 轻量看板年度订阅',          28.50, '2026-06-05', 'SIGNED'),
    ('user-a', 3, 'HT-2026-A03', '海外仓智能排班系统集成合同',   118.00, '2026-09-19', 'SIGNED'),
    ('user-a', 4, 'HT-2026-A04', '供应链协同平台实施协议',        85.00, '2026-10-08', 'SIGNED'),
    ('user-a', 5, 'HT-2026-A05', '港口调度大模型试点项目',       260.00, '2026-11-15', 'SIGNED'),
    ('user-b', 6, 'HT-2026-B01', '机密算力集群战略合作协议',     520.00, '2026-05-01', 'SIGNED'),
    ('user-b', 7, 'HT-2026-B02', 'AI 药物筛选平台授权合同',      310.00, '2026-08-21', 'SIGNED'),
    ('user-b', 8, 'HT-2026-B03', '光伏预测服务试运行协议',        42.00, '2026-11-03', 'SIGNED');
