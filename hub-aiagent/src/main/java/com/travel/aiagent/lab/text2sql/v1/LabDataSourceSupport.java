package com.travel.aiagent.lab.text2sql.v1;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/**
 * 为 {@code lab_text2sql} 隔离实验库提供独立的 {@link JdbcTemplate}。
 *
 * <p>刻意<b>不注册</b> {@code DataSource} / {@code JdbcTemplate} Spring Bean，避免与主业务库
 * {@code travel_hub} 的自动装配冲突，也不影响无数据库环境下的 {@code -Pci} 单测运行。
 */
@Slf4j
@Component
public class LabDataSourceSupport {

    private static final String DEFAULT_URL = "jdbc:postgresql://localhost:5432/lab_text2sql";
    private static final String DEFAULT_USER = "travel";
    private static final String DEFAULT_PASS = "travel123";

    private final Environment environment;
    private volatile JdbcTemplate cachedJdbcTemplate;

    public LabDataSourceSupport(Environment environment) {
        this.environment = environment;
    }

    public JdbcTemplate getJdbcTemplate() {
        JdbcTemplate local = this.cachedJdbcTemplate;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (this.cachedJdbcTemplate == null) {
                this.cachedJdbcTemplate = buildJdbcTemplate();
            }
            return this.cachedJdbcTemplate;
        }
    }

    private JdbcTemplate buildJdbcTemplate() {
        String explicitUrl = environment.getProperty("lab.text2sql.datasource.url");
        String baseUrl = environment.getProperty("spring.datasource.url");
        String url = (explicitUrl != null && !explicitUrl.isBlank())
                ? explicitUrl
                : deriveLabUrl(baseUrl);

        String username = firstNonBlank(
                environment.getProperty("lab.text2sql.datasource.username"),
                environment.getProperty("spring.datasource.username"),
                DEFAULT_USER);
        String password = firstNonBlank(
                environment.getProperty("lab.text2sql.datasource.password"),
                environment.getProperty("spring.datasource.password"),
                DEFAULT_PASS);

        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setUrl(url);
        ds.setUsername(username);
        ds.setPassword(password);

        log.info("[Lab-Text2SQL] 初始化隔离库 JdbcTemplate | url={} | user={}", url, username);
        return new JdbcTemplate(ds);
    }

    static String deriveLabUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return DEFAULT_URL;
        }
        int qIdx = baseUrl.indexOf('?');
        String prefix = qIdx >= 0 ? baseUrl.substring(0, qIdx) : baseUrl;
        String suffix = qIdx >= 0 ? baseUrl.substring(qIdx) : "";
        int lastSlash = prefix.lastIndexOf('/');
        if (lastSlash < 0) {
            return DEFAULT_URL;
        }
        return prefix.substring(0, lastSlash + 1) + "lab_text2sql" + suffix;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }
}
