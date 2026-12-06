package com.travel.aiagent.lab.text2sql.v2;

import com.travel.aiagent.lab.text2sql.v1.AccountSummaryVO;
import com.travel.aiagent.lab.text2sql.v1.LabDataSourceSupport;
import com.travel.aiagent.lab.text2sql.v2.DslQueryCompiler.ColumnBinding;
import com.travel.aiagent.lab.text2sql.v2.DslQueryCompiler.CompiledQuery;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v2 DSL 编译后 SQL 的只读执行器（自动应用脱敏策略并计算全量 {@code totalCount}）。
 */
@Slf4j
@Repository
public class CrmDslRepository {

    private final LabDataSourceSupport dataSourceSupport;
    private final JdbcTemplate directJdbcTemplate;

    @Autowired
    public CrmDslRepository(LabDataSourceSupport dataSourceSupport) {
        this.dataSourceSupport = dataSourceSupport;
        this.directJdbcTemplate = null;
    }

    public CrmDslRepository(JdbcTemplate directJdbcTemplate) {
        this.dataSourceSupport = null;
        this.directJdbcTemplate = directJdbcTemplate;
    }

    public ExecutionResult execute(CompiledQuery compiled) {
        JdbcTemplate jdbc = directJdbcTemplate != null ? directJdbcTemplate : dataSourceSupport.getJdbcTemplate();
        log.info(" data sql -> {} ", compiled.dataSql());
        List<Map<String, Object>> rows = jdbc.query(compiled.dataSql(), (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            for (ColumnBinding col : compiled.columns()) {
                Object val = rs.getObject(col.outputKey());
                if (col.maskPhone()) {
                    val = AccountSummaryVO.maskMobile(val == null ? null : val.toString());
                } else if (val instanceof java.sql.Date sqlDate) {
                    val = sqlDate.toLocalDate().toString();
                }
                row.put(col.outputKey(), val);
            }
            return row;
        }, compiled.dataParams().toArray());

        long totalCount = rows.size();
        if (compiled.countSql() != null) {
            Long counted = jdbc.queryForObject(compiled.countSql(), Long.class, compiled.countParams().toArray());
            if (counted != null) {
                totalCount = counted;
            }
        }

        List<String> columnNames = compiled.columns().stream().map(ColumnBinding::outputKey).toList();
        return new ExecutionResult(totalCount, columnNames, rows);
    }

    public record ExecutionResult(
            long totalCount,
            List<String> columns,
            List<Map<String, Object>> rows
    ) {
    }
}
