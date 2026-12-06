package com.travel.aiagent.lab.text2sql.v1;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 方案一（底线止血）只读 DAO。
 *
 * <p>所有查询必须：
 * <ol>
 *   <li>显式列名投影（禁止 {@code SELECT *}，不取 {@code email}，手机号在映射层脱敏）</li>
 *   <li>强制绑定来自后端鉴权上下文的 {@code creator_id = ?}</li>
 *   <li>全部参数化绑定（{@code ?} 占位符）并强制 {@code LIMIT}</li>
 * </ol>
 */
@Repository
public class LabCrmReadRepository {

    private final LabDataSourceSupport dataSourceSupport;
    private final JdbcTemplate directJdbcTemplate;

    @Autowired
    public LabCrmReadRepository(LabDataSourceSupport dataSourceSupport) {
        this.dataSourceSupport = dataSourceSupport;
        this.directJdbcTemplate = null;
    }

    /** 便于单测直接传入 H2 / Mock JdbcTemplate。 */
    public LabCrmReadRepository(JdbcTemplate directJdbcTemplate) {
        this.dataSourceSupport = null;
        this.directJdbcTemplate = directJdbcTemplate;
    }

    public List<AccountSummaryVO> listAccounts(String creatorId, AccountSearchReq req) {
        if (creatorId == null || creatorId.isBlank()) {
            throw new IllegalArgumentException("认证归属人 creatorId 不能为空");
        }
        if (req == null || !req.hasAtLeastOneFilter()) {
            throw new IllegalArgumentException("至少必须提供一个有效筛选条件，禁止无条件拖库");
        }

        LocalDate createdAfter = req.parseCreatedAfterOrNull();
        StringBuilder sql = new StringBuilder(
                "SELECT id, company_name, industry, city, mobile, created_at "
                        + "FROM crm_account WHERE creator_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(creatorId);

        if (isNotBlank(req.getCompanyName())) {
            sql.append(" AND company_name LIKE ?");
            params.add("%" + req.getCompanyName().trim() + "%");
        }
        if (isNotBlank(req.getIndustry())) {
            sql.append(" AND industry LIKE ?");
            params.add("%" + req.getIndustry().trim() + "%");
        }
        if (isNotBlank(req.getCity())) {
            sql.append(" AND city = ?");
            params.add(req.getCity().trim());
        }
        if (createdAfter != null) {
            sql.append(" AND created_at >= ?");
            params.add(Date.valueOf(createdAfter));
        }

        sql.append(" ORDER BY created_at DESC, id ASC LIMIT ?");
        params.add(req.effectiveLimit());

        JdbcTemplate jdbc = directJdbcTemplate != null ? directJdbcTemplate : dataSourceSupport.getJdbcTemplate();
        return jdbc.query(sql.toString(), (rs, rowNum) -> {
            Date sqlDate = rs.getDate("created_at");
            LocalDate created = Optional.ofNullable(sqlDate).map(Date::toLocalDate).orElse(null);
            return new AccountSummaryVO(
                    rs.getLong("id"),
                    rs.getString("company_name"),
                    rs.getString("industry"),
                    rs.getString("city"),
                    AccountSummaryVO.maskMobile(rs.getString("mobile")),
                    created
            );
        }, params.toArray());
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
