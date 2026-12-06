package com.travel.aiagent.lab.text2sql.v3;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * v3 动态 Schema 单一真源（SSoT）：直接从 PostgreSQL 视图元数据与 {@code COMMENT ON COLUMN} 反射视图结构。
 *
 * <p>新增或修改安全视图中的白名单字段与注释后，Prompt 会自动感知（带 60s 轻量缓存），无需再手动同步 Java 枚举与工具描述。
 */
@Slf4j
@Component
public class LabV3SchemaCatalog {

    private static final long CACHE_TTL_MS = 60_000L;

    private static final String INTROSPECT_SQL = """
            SELECT
                c.table_name,
                obj_description(cls.oid, 'pg_class') AS table_comment,
                c.column_name,
                c.data_type,
                col_description(cls.oid, c.ordinal_position) AS col_comment
            FROM information_schema.columns c
            JOIN pg_catalog.pg_class cls ON cls.relname = c.table_name
            JOIN pg_catalog.pg_namespace ns ON ns.oid = cls.relnamespace AND ns.nspname = c.table_schema
            WHERE c.table_schema = 'public'
              AND c.table_name IN ('v_crm_account_safe', 'v_crm_contract_safe')
            ORDER BY c.table_name, c.ordinal_position
            """;

    private final JdbcTemplate directJdbc;
    private final Environment environment;
    private final AtomicReference<CachedSchema> cache = new AtomicReference<>();
    private volatile JdbcTemplate lazyReaderJdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public LabV3SchemaCatalog(Environment environment) {
        this.environment = environment;
        this.directJdbc = null;
    }

    public LabV3SchemaCatalog(JdbcTemplate directJdbc) {
        this.environment = null;
        this.directJdbc = directJdbc;
    }

    public String getSchemaPromptBlock() {
        CachedSchema current = cache.get();
        long now = System.currentTimeMillis();
        if (current != null && (now - current.loadedAtMs()) < CACHE_TTL_MS) {
            return current.promptText();
        }
        String loaded = loadSchemaFromDbOrFallback();
        cache.set(new CachedSchema(loaded, now));
        return loaded;
    }

    private String loadSchemaFromDbOrFallback() {
        try {
            JdbcTemplate jdbc = directJdbc != null ? directJdbc : getOrCreateReaderJdbc();
            List<Map<String, Object>> rows = jdbc.queryForList(INTROSPECT_SQL);
            if (rows.isEmpty()) {
                return fallbackSchema();
            }

            Map<String, List<Map<String, Object>>> byTable = rows.stream()
                    .collect(Collectors.groupingBy(
                            r -> String.valueOf(r.get("table_name")),
                            java.util.LinkedHashMap::new,
                            Collectors.toList()));

            StringBuilder sb = new StringBuilder();
            byTable.forEach((table, cols) -> {
                String tComment = cols.get(0).get("table_comment") != null
                        ? cols.get(0).get("table_comment").toString() : "";
                sb.append("### 视图 `").append(table).append("`");
                if (!tComment.isBlank()) {
                    sb.append("（").append(tComment).append("）");
                }
                sb.append("\n");
                for (Map<String, Object> col : cols) {
                    sb.append("- `").append(col.get("column_name"))
                            .append("` (").append(col.get("data_type")).append(")");
                    Object cc = col.get("col_comment");
                    if (cc != null && !cc.toString().isBlank()) {
                        sb.append("：").append(cc);
                    }
                    sb.append("\n");
                }
                sb.append("\n");
            });
            return sb.toString();
        } catch (Exception e) {
            log.warn("[Lab-v3] 动态读取 PostgreSQL 元数据失败，使用内置兜底 Schema | reason={}", e.getMessage());
            return fallbackSchema();
        }
    }

    private JdbcTemplate getOrCreateReaderJdbc() {
        JdbcTemplate local = lazyReaderJdbc;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (lazyReaderJdbc == null) {
                DriverManagerDataSource ds = new DriverManagerDataSource();
                ds.setDriverClassName("org.postgresql.Driver");
                ds.setUrl(prop("lab.text2sql.v3.datasource.url", "jdbc:postgresql://localhost:5432/lab_text2sql"));
                ds.setUsername(prop("lab.text2sql.v3.datasource.username", "lab_v3_reader"));
                ds.setPassword(prop("lab.text2sql.v3.datasource.password", "lab_v3_readonly"));
                lazyReaderJdbc = new JdbcTemplate(ds);
            }
            return lazyReaderJdbc;
        }
    }

    private String prop(String key, String fallback) {
        if (environment == null) {
            return fallback;
        }
        String val = environment.getProperty(key);
        return (val != null && !val.isBlank()) ? val : fallback;
    }

    private static String fallbackSchema() {
        return """
                ### 视图 `v_crm_account_safe`（客户只读安全视图）
                - `id` (bigint)：客户主键 ID（关联 v_crm_contract_safe.account_id）
                - `creator_id` (character varying)：归属人 ID（由系统隔离）
                - `company_name` (character varying)：客户公司全称
                - `industry` (character varying)：所属行业
                - `city` (character varying)：所在城市
                - `masked_mobile` (text)：已脱敏手机号
                - `paid_amount` (numeric)：历史累计支付金额（元）
                - `last_paid_at` (date)：最近支付日期
                - `created_at` (date)：客户创建日期

                ### 视图 `v_crm_contract_safe`（合同只读安全视图）
                - `id` (bigint)：合同主键 ID
                - `creator_id` (character varying)：归属人 ID（由系统隔离）
                - `account_id` (bigint)：关联客户 ID
                - `contract_no` (character varying)：合同编号
                - `title` (character varying)：合同标题
                - `amount_wan` (numeric)：合同金额（万元）
                - `signed_at` (date)：签约日期
                - `status` (character varying)：合同状态（如 SIGNED）
                """;
    }

    private record CachedSchema(String promptText, long loadedAtMs) {
    }
}
