package com.travel.aiagent.lab.text2sql.v2;

import java.util.List;

/**
 * v2 受控逻辑宽表视图枚举。
 *
 * <p>模型只能从预设的受控视图里挑选查询视角，绝不开放任意物理表或任意自由 JOIN：
 * <ul>
 *   <li>{@link #ACCOUNT}：客户单表视图</li>
 *   <li>{@link #ACCOUNT_CONTRACT}：客户 + 合同联合只读宽表（INNER JOIN 天然过滤掉未签合同的企业）</li>
 * </ul>
 */
public enum CrmEntity {

    ACCOUNT(
            "crm_account a",
            "a.creator_id = ?",
            1,
            List.of("id", "companyName", "industry", "city", "paidAmount", "lastPaidAt", "mobile", "createdAt"),
            "createdAt"
    ),

    ACCOUNT_CONTRACT(
            "crm_contract c INNER JOIN crm_account a ON c.account_id = a.id AND c.creator_id = a.creator_id",
            "a.creator_id = ? AND c.creator_id = ?",
            2,
            List.of("accountId", "companyName", "industry", "city", "contractNo", "contractTitle", "amountWan", "signedAt", "contractStatus"),
            "signedAt"
    );

    private final String fromClause;
    private final String tenantWhereClause;
    private final int tenantParamCount;
    private final List<String> defaultSelectFields;
    private final String defaultSortField;

    CrmEntity(String fromClause, String tenantWhereClause, int tenantParamCount,
              List<String> defaultSelectFields, String defaultSortField) {
        this.fromClause = fromClause;
        this.tenantWhereClause = tenantWhereClause;
        this.tenantParamCount = tenantParamCount;
        this.defaultSelectFields = defaultSelectFields;
        this.defaultSortField = defaultSortField;
    }

    public String fromClause() {
        return fromClause;
    }

    public String tenantWhereClause() {
        return tenantWhereClause;
    }

    public int tenantParamCount() {
        return tenantParamCount;
    }

    public List<String> defaultSelectFields() {
        return defaultSelectFields;
    }

    public String defaultSortField() {
        return defaultSortField;
    }

    public static CrmEntity parseOrThrow(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("entity 不能为空，仅允许 ACCOUNT 或 ACCOUNT_CONTRACT");
        }
        try {
            return CrmEntity.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知查询视图 entity=" + raw + "，仅允许 ACCOUNT 或 ACCOUNT_CONTRACT");
        }
    }
}
