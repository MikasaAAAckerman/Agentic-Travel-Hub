package com.travel.aiagent.lab.text2sql.v3;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v3 PostgreSQL 非超管只读 + RLS 内核隔离执行器。
 *
 * <p>每次查询都在独立只读事务中执行：
 * <ol>
 *   <li>使用受限只读角色 {@code lab_v3_reader}（非超管，确保无法绕过 RLS）</li>
 *   <li>事务内执行 {@code set_config('app.current_user_id', ?, true)} 激活 Postgres 行级安全策略</li>
 *   <li>设置 {@code SET LOCAL statement_timeout = '3000ms'} 兜底慢查询</li>
 *   <li>通过 {@link ResultSetMetaData} 动态接列，无需提前写死 DO 类</li>
 * </ol>
 */
@Slf4j
@Repository
public class V3ReadOnlyExecutor {

    private final Environment environment;
    private final JdbcTemplate directJdbc;
    private final TransactionTemplate directTxTemplate;
    private volatile Engine lazyEngine;

    @Autowired
    public V3ReadOnlyExecutor(Environment environment) {
        this.environment = environment;
        this.directJdbc = null;
        this.directTxTemplate = null;
    }

    public V3ReadOnlyExecutor(JdbcTemplate directJdbc, TransactionTemplate directTxTemplate) {
        this.environment = null;
        this.directJdbc = directJdbc;
        this.directTxTemplate = directTxTemplate;
    }

    public ExecutionResult executeWithRls(String userId, String safeSql) {
        Engine engine = resolveEngine();
        return engine.txTemplate().execute(status -> {
            engine.jdbc().queryForObject("SELECT set_config('app.current_user_id', ?, true)", String.class, userId);
            engine.jdbc().execute("SET LOCAL statement_timeout = '3000ms'");

            List<String> columns = new ArrayList<>();
            List<Map<String, Object>> rows = engine.jdbc().query(safeSql, rs -> {
                ResultSetMetaData md = rs.getMetaData();
                int count = md.getColumnCount();
                for (int i = 1; i <= count; i++) {
                    columns.add(md.getColumnLabel(i));
                }
                List<Map<String, Object>> list = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= count; i++) {
                        Object val = rs.getObject(i);
                        if (val instanceof java.sql.Date sqlDate) {
                            val = sqlDate.toLocalDate().toString();
                        }
                        row.put(columns.get(i - 1), val);
                    }
                    list.add(row);
                }
                return list;
            });
            return new ExecutionResult(columns, rows != null ? rows : List.of());
        });
    }

    private Engine resolveEngine() {
        if (directJdbc != null) {
            TransactionTemplate tx = directTxTemplate != null
                    ? directTxTemplate
                    : new TransactionTemplate(new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                        @Override protected Object doGetTransaction() { return new Object(); }
                        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
                        @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                        @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                    });
            return new Engine(directJdbc, tx);
        }
        Engine local = lazyEngine;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (lazyEngine == null) {
                DriverManagerDataSource ds = new DriverManagerDataSource();
                ds.setDriverClassName("org.postgresql.Driver");
                String url = prop("lab.text2sql.v3.datasource.url", "jdbc:postgresql://localhost:5432/lab_text2sql");
                String user = prop("lab.text2sql.v3.datasource.username", "lab_v3_reader");
                String pass = prop("lab.text2sql.v3.datasource.password", "lab_v3_readonly");
                ds.setUrl(url);
                ds.setUsername(user);
                ds.setPassword(pass);

                JdbcTemplate jdbc = new JdbcTemplate(ds);
                TransactionTemplate tx = buildReadOnlyTx(ds);
                log.info("[Lab-v3] 初始化非超管 PG RLS 执行器 | url={} | role={}", url, user);
                lazyEngine = new Engine(jdbc, tx);
            }
            return lazyEngine;
        }
    }

    private static TransactionTemplate buildReadOnlyTx(DataSource ds) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);
        return tx;
    }

    private String prop(String key, String fallback) {
        if (environment == null) {
            return fallback;
        }
        String val = environment.getProperty(key);
        return (val != null && !val.isBlank()) ? val : fallback;
    }

    private record Engine(JdbcTemplate jdbc, TransactionTemplate txTemplate) {
    }

    public record ExecutionResult(List<String> columns, List<Map<String, Object>> rows) {
    }
}
