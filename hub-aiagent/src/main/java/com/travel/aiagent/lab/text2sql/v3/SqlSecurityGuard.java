package com.travel.aiagent.lab.text2sql.v3;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * v3 应用层硬核安检门：基于 {@code JSqlParser} 的 AST 校验与租户隔离重写器。
 *
 * <p>核心防线（全部在纯 AST 上完成，绝不依赖脆弱的正则拦截）：
 * <ol>
 *   <li>只允许单条 {@code SELECT} 语句（多语句、DML、DDL、COPY/CALL 直接毙掉）</li>
 *   <li>表名白名单：仅放行安全只读视图 {@code v_crm_account_safe} / {@code v_crm_contract_safe}（以及当前 SQL 自声明的 CTE）</li>
 *   <li>禁止 {@code SELECT *} / {@code t.*}（但允许聚合 {@code COUNT(*)}），禁止 {@code email} 列引用</li>
 *   <li>禁用 {@code pg_sleep} / {@code pg_read_file} / {@code set_config} 等危险数据库函数</li>
 *   <li>穿透子查询、{@code JOIN}、{@code UNION}、CTE，往每个 {@code PlainSelect} 强制注入归属隔离（包裹原 {@code WHERE} 括号，防 {@code OR} 优先级逃逸）</li>
 *   <li>外层强制 {@code LIMIT <= 50} 防拖库</li>
 * </ol>
 */
@Component
public class SqlSecurityGuard {

    public static final int MAX_LIMIT = 50;

    private static final Pattern SAFE_USER_ID = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final Set<String> ALLOWED_VIEWS = Set.of("v_crm_account_safe", "v_crm_contract_safe");
    private static final Set<String> FORBIDDEN_COLUMNS = Set.of("email");
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "pg_sleep", "pg_read_file", "pg_read_binary_file", "pg_ls_dir",
            "lo_import", "lo_export", "dblink", "dblink_exec",
            "query_to_xml", "set_config", "current_setting"
    );

    public record GuardedSql(
            String originalSql,
            String safeSql,
            Set<String> referencedViews
    ) {
    }

    public GuardedSql validateAndRewrite(String rawSql, String currentUserId) {
        if (currentUserId == null || !SAFE_USER_ID.matcher(currentUserId).matches()) {
            throw new IllegalArgumentException("非法用户身份标识，拒绝执行 SQL");
        }
        if (rawSql == null || rawSql.isBlank()) {
            throw new IllegalArgumentException("SQL 不能为空");
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(rawSql.trim());
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("SQL 语法解析失败，请输出标准 PostgreSQL SELECT 查询：" + e.getMessage());
        }

        if (statements == null || statements.getStatements().size() != 1) {
            throw new IllegalArgumentException("仅允许执行单条 SELECT 查询语句，禁止多语句拼接");
        }

        Statement stmt = statements.getStatements().get(0);
        if (!(stmt instanceof Select select)) {
            throw new IllegalArgumentException("仅允许只读 SELECT 查询，拒绝非查询语句：" + stmt.getClass().getSimpleName());
        }

        Set<String> cteNames = collectCteNames(select);
        Set<String> usedViews = new LinkedHashSet<>();

        // 1. 先检查全部表名与危险函数/敏感列，再改写 AST
        validateAndRewriteSelect(select, currentUserId, cteNames, usedViews);
        if (usedViews.isEmpty()) {
            throw new IllegalArgumentException("SQL 必须查询允许的安全视图：" + ALLOWED_VIEWS);
        }

        // 2. 强制外层 LIMIT 上限
        enforceOuterLimit(select);

        return new GuardedSql(rawSql.trim(), select.toString(), Set.copyOf(usedViews));
    }

    private Set<String> collectCteNames(Select select) {
        Set<String> ctes = new HashSet<>();
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getAlias() != null && item.getAlias().getName() != null) {
                    ctes.add(stripQuotes(item.getAlias().getName()).toLowerCase(Locale.ROOT));
                }
            }
        }
        return ctes;
    }

    private void validateAndRewriteSelect(Select select, String userId, Set<String> cteNames, Set<String> usedViews) {
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getSelect() != null) {
                    validateAndRewriteSelect(item.getSelect(), userId, cteNames, usedViews);
                }
            }
        }
        if (select instanceof PlainSelect plainSelect) {
            handlePlainSelect(plainSelect, userId, cteNames, usedViews);
        } else if (select instanceof SetOperationList setOpList) {
            if (setOpList.getSelects() != null) {
                for (Select sub : setOpList.getSelects()) {
                    validateAndRewriteSelect(sub, userId, cteNames, usedViews);
                }
            }
        } else if (select instanceof ParenthesedSelect parenSelect) {
            if (parenSelect.getSelect() != null) {
                validateAndRewriteSelect(parenSelect.getSelect(), userId, cteNames, usedViews);
            }
        }
    }

    private void handlePlainSelect(PlainSelect ps, String userId, Set<String> cteNames, Set<String> usedViews) {
        // 1. 禁止顶层 SELECT * / t.*（允许 COUNT(*)）
        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                Expression expr = item.getExpression();
                if (expr instanceof AllColumns || expr instanceof AllTableColumns) {
                    throw new IllegalArgumentException("禁止使用 SELECT * 或 别名.*，请显式列出需要查询的安全视图字段");
                }
            }
        }

        // 2. 校验表名白名单 + 收集需要强制注入 creator_id 的别名/表名
        List<String> tenantQualifiers = new ArrayList<>();
        inspectFromItem(ps.getFromItem(), userId, cteNames, usedViews, tenantQualifiers);
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                inspectFromItem(join.getFromItem(), userId, cteNames, usedViews, tenantQualifiers);
            }
        }

        // 3. 递归扫描 SelectItems / WHERE / JOIN ON / GROUP BY / HAVING 中的子查询、危险函数和敏感列
        ExpressionSecurityScanner scanner = new ExpressionSecurityScanner(userId, cteNames, usedViews);
        scanner.scanPlainSelectExpressions(ps);

        // 4. 在 WHERE 注入 creator_id = 'userId'，并把原 WHERE 整体包进括号防止 OR 优先级逃逸！
        if (!tenantQualifiers.isEmpty()) {
            Expression injected = buildTenantPredicate(tenantQualifiers, userId);
            Expression originalWhere = ps.getWhere();
            if (originalWhere == null) {
                ps.setWhere(injected);
            } else {
                ps.setWhere(new AndExpression(new Parenthesis(originalWhere), injected));
            }
        }
    }

    private void inspectFromItem(FromItem fromItem, String userId, Set<String> cteNames,
                                 Set<String> usedViews, List<String> tenantQualifiers) {
        if (fromItem == null) {
            return;
        }
        if (fromItem instanceof Table table) {
            if (table.getSchemaName() != null && !"public".equalsIgnoreCase(stripQuotes(table.getSchemaName()))) {
                throw new IllegalArgumentException("禁止跨 Schema 访问表：" + table.getFullyQualifiedName());
            }
            String cleanName = stripQuotes(table.getName()).toLowerCase(Locale.ROOT);
            if (cteNames.contains(cleanName)) {
                return;
            }
            if (!ALLOWED_VIEWS.contains(cleanName)) {
                throw new IllegalArgumentException("表或视图不在白名单中：" + table.getName() + "（仅允许 " + ALLOWED_VIEWS + "）");
            }
            usedViews.add(cleanName);
            String qualifier = (table.getAlias() != null && table.getAlias().getName() != null)
                    ? table.getAlias().getName()
                    : table.getName();
            tenantQualifiers.add(qualifier);
        } else if (fromItem instanceof ParenthesedSelect subSelect) {
            if (subSelect.getSelect() != null) {
                validateAndRewriteSelect(subSelect.getSelect(), userId, cteNames, usedViews);
            }
        } else {
            throw new IllegalArgumentException("不支持的数据源类型：" + fromItem.getClass().getSimpleName());
        }
    }

    private static Expression buildTenantPredicate(List<String> qualifiers, String userId) {
        Expression combined = null;
        for (String q : qualifiers) {
            EqualsTo eq = new EqualsTo(new Column(new Table(q), "creator_id"), new StringValue(userId));
            combined = (combined == null) ? eq : new AndExpression(combined, eq);
        }
        return qualifiers.size() > 1 ? new Parenthesis(combined) : combined;
    }

    private static void enforceOuterLimit(Select select) {
        Limit limit = null;
        if (select instanceof PlainSelect ps) {
            limit = ps.getLimit();
            if (limit == null) {
                limit = new Limit();
                limit.setRowCount(new LongValue(MAX_LIMIT));
                ps.setLimit(limit);
                return;
            }
        } else if (select instanceof SetOperationList sol) {
            limit = sol.getLimit();
            if (limit == null) {
                limit = new Limit();
                limit.setRowCount(new LongValue(MAX_LIMIT));
                sol.setLimit(limit);
                return;
            }
        } else {
            return;
        }

        Expression rowCount = limit.getRowCount();
        if (rowCount instanceof LongValue lv) {
            if (lv.getValue() <= 0 || lv.getValue() > MAX_LIMIT) {
                limit.setRowCount(new LongValue(MAX_LIMIT));
            }
        } else {
            limit.setRowCount(new LongValue(MAX_LIMIT));
        }
    }

    private static String stripQuotes(String identifier) {
        if (identifier == null) {
            return "";
        }
        return identifier.replace("\"", "").replace("`", "");
    }

    /**
     * 遍历表达式树，拦截危险函数、敏感列，并递归处理嵌套子查询（WHERE EXISTS / IN / scalar subquery）。
     */
    private final class ExpressionSecurityScanner extends TablesNamesFinder {

        private final String userId;
        private final Set<String> cteNames;
        private final Set<String> usedViews;

        private ExpressionSecurityScanner(String userId, Set<String> cteNames, Set<String> usedViews) {
            this.userId = userId;
            this.cteNames = cteNames;
            this.usedViews = usedViews;
            init(false);
        }

        void scanPlainSelectExpressions(PlainSelect ps) {
            if (ps.getSelectItems() != null) {
                for (SelectItem<?> item : ps.getSelectItems()) {
                    if (item.getExpression() != null) {
                        item.getExpression().accept(this);
                    }
                }
            }
            if (ps.getJoins() != null) {
                for (Join join : ps.getJoins()) {
                    if (join.getOnExpressions() != null) {
                        join.getOnExpressions().forEach(e -> e.accept(this));
                    }
                }
            }
            if (ps.getWhere() != null) {
                ps.getWhere().accept(this);
            }
            if (ps.getGroupBy() != null && ps.getGroupBy().getGroupByExpressionList() != null) {
                ps.getGroupBy().getGroupByExpressionList().forEach(e -> ((Expression) e).accept(this));
            }
            if (ps.getHaving() != null) {
                ps.getHaving().accept(this);
            }
            if (ps.getOrderByElements() != null) {
                ps.getOrderByElements().forEach(o -> {
                    if (o.getExpression() != null) {
                        o.getExpression().accept(this);
                    }
                });
            }
        }

        @Override
        public void visit(Column tableColumn) {
            String colName = stripQuotes(tableColumn.getColumnName()).toLowerCase(Locale.ROOT);
            if (FORBIDDEN_COLUMNS.contains(colName)) {
                throw new IllegalArgumentException("禁止查询敏感字段：" + colName);
            }
            super.visit(tableColumn);
        }

        @Override
        public void visit(Function function) {
            String fnName = stripQuotes(function.getName()).toLowerCase(Locale.ROOT);
            if (FORBIDDEN_FUNCTIONS.contains(fnName)) {
                throw new IllegalArgumentException("禁止调用危险函数：" + fnName);
            }
            super.visit(function);
        }

        @Override
        public void visit(ParenthesedSelect selectBody) {
            if (selectBody.getSelect() != null) {
                validateAndRewriteSelect(selectBody.getSelect(), userId, cteNames, usedViews);
            }
        }

        @Override
        public void visit(Table tableName) {
            String cleanName = stripQuotes(tableName.getName()).toLowerCase(Locale.ROOT);
            if (!cteNames.contains(cleanName) && !ALLOWED_VIEWS.contains(cleanName)) {
                throw new IllegalArgumentException("表或视图不在白名单中：" + tableName.getName());
            }
        }
    }
}
