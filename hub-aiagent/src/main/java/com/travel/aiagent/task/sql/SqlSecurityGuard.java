package com.travel.aiagent.task.sql;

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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 清单查询的应用层门禁。只放行 {@code v_travel_task_detail_safe}，
 * {@code user_id} 与 {@code session_id}（窗口隔离）直接写进 {@code WHERE} 槽位，不拼字符串尾巴。
 * {@code chat_id}（对话轮次）开放给业务条件自由筛选（如 {@code chat_id < 当前轮}）。
 */
public class SqlSecurityGuard {

    public static final int MAX_LIMIT = 50;
    public static final String VIEW = "v_travel_task_detail_safe";

    private static final Pattern USER_ID = Pattern.compile("^[0-9]{1,20}$");
    private static final Pattern SESSION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "pg_sleep", "pg_read_file", "pg_read_binary_file", "pg_ls_dir",
            "lo_import", "lo_export", "dblink", "dblink_exec",
            "query_to_xml", "set_config", "current_setting"
    );

    public String validateAndRewrite(String rawSql, String userId, String sessionId) {
        if (userId == null || !USER_ID.matcher(userId).matches()) {
            throw new IllegalArgumentException("非法用户身份，拒绝执行 SQL");
        }
        if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法对话窗口，拒绝执行 SQL");
        }
        if (rawSql == null || rawSql.isBlank()) {
            throw new IllegalArgumentException("SQL 不能为空");
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(rawSql.trim());
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("SQL 语法解析失败：" + e.getMessage());
        }
        if (statements == null || statements.size() != 1) {
            throw new IllegalArgumentException("仅允许单条 SELECT");
        }
        Statement statement = statements.get(0);
        if (!(statement instanceof Select select)) {
            throw new IllegalArgumentException("仅允许只读 SELECT");
        }

        Set<String> cteNames = collectCteNames(select);
        boolean sawView = rewrite(select, userId, sessionId, cteNames);
        if (!sawView) {
            throw new IllegalArgumentException("SQL 必须查询视图 " + VIEW);
        }
        enforceOuterLimit(select);
        return select.toString();
    }

    private boolean rewrite(Select select, String userId, String sessionId, Set<String> cteNames) {
        boolean sawView = false;
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getSelect() != null) {
                    sawView |= rewrite(item.getSelect(), userId, sessionId, cteNames);
                }
            }
        }
        if (select instanceof PlainSelect plainSelect) {
            sawView |= rewritePlain(plainSelect, userId, sessionId, cteNames);
        } else if (select instanceof SetOperationList setOperationList && setOperationList.getSelects() != null) {
            for (Select part : setOperationList.getSelects()) {
                sawView |= rewrite(part, userId, sessionId, cteNames);
            }
        } else if (select instanceof ParenthesedSelect parenthesedSelect && parenthesedSelect.getSelect() != null) {
            sawView |= rewrite(parenthesedSelect.getSelect(), userId, sessionId, cteNames);
        }
        return sawView;
    }

    private boolean rewritePlain(PlainSelect plainSelect, String userId, String sessionId, Set<String> cteNames) {
        if (plainSelect.getSelectItems() != null) {
            for (SelectItem<?> item : plainSelect.getSelectItems()) {
                Expression expression = item.getExpression();
                if (expression instanceof AllColumns || expression instanceof AllTableColumns) {
                    throw new IllegalArgumentException("禁止 SELECT *，请写出要查询的列");
                }
            }
        }

        List<String> qualifiers = new ArrayList<>();
        boolean sawView = inspectFrom(plainSelect.getFromItem(), userId, sessionId, cteNames, qualifiers);
        if (plainSelect.getJoins() != null) {
            for (Join join : plainSelect.getJoins()) {
                sawView |= inspectFrom(join.getFromItem(), userId, sessionId, cteNames, qualifiers);
            }
        }
        new ExpressionSecurityScanner(userId, sessionId, cteNames).scan(plainSelect);

        if (!qualifiers.isEmpty()) {
            Expression injected = tenantPredicate(qualifiers, userId, sessionId);
            Expression original = plainSelect.getWhere();
            plainSelect.setWhere(original == null
                    ? injected
                    : new AndExpression(new Parenthesis(original), injected));
        }
        return sawView;
    }

    private boolean inspectFrom(FromItem fromItem, String userId, String sessionId,
                                Set<String> cteNames, List<String> qualifiers) {
        if (fromItem == null) {
            return false;
        }
        if (fromItem instanceof Table table) {
            if (table.getSchemaName() != null && !"public".equalsIgnoreCase(strip(table.getSchemaName()))) {
                throw new IllegalArgumentException("禁止跨 schema 访问");
            }
            String name = strip(table.getName()).toLowerCase(Locale.ROOT);
            if (cteNames.contains(name)) {
                return false;
            }
            if (!VIEW.equals(name)) {
                throw new IllegalArgumentException("表或视图不在白名单中：" + table.getName());
            }
            String qualifier = table.getAlias() != null && table.getAlias().getName() != null
                    ? table.getAlias().getName()
                    : table.getName();
            qualifiers.add(qualifier);
            return true;
        }
        if (fromItem instanceof ParenthesedSelect subSelect && subSelect.getSelect() != null) {
            return rewrite(subSelect.getSelect(), userId, sessionId, cteNames);
        }
        throw new IllegalArgumentException("不支持的数据源：" + fromItem.getClass().getSimpleName());
    }

    private static Expression tenantPredicate(List<String> qualifiers, String userId, String sessionId) {
        Expression combined = null;
        for (String qualifier : qualifiers) {
            Expression one = new AndExpression(
                    equals(qualifier, "user_id", userId),
                    equals(qualifier, "session_id", sessionId));
            combined = combined == null ? one : new AndExpression(combined, new Parenthesis(one));
        }
        return qualifiers.size() > 1 ? new Parenthesis(combined) : combined;
    }

    private static EqualsTo equals(String qualifier, String column, String value) {
        return new EqualsTo(new Column(new Table(qualifier), column), new StringValue(value));
    }

    private static void enforceOuterLimit(Select select) {
        if (select instanceof PlainSelect plainSelect) {
            cap(plainSelect.getLimit(), limit -> plainSelect.setLimit(limit));
        } else if (select instanceof SetOperationList setOperationList) {
            cap(setOperationList.getLimit(), setOperationList::setLimit);
        }
    }

    private static void cap(Limit current, java.util.function.Consumer<Limit> setter) {
        if (current == null || !(current.getRowCount() instanceof LongValue row) || row.getValue() <= 0 || row.getValue() > MAX_LIMIT) {
            Limit limit = current == null ? new Limit() : current;
            limit.setRowCount(new LongValue(MAX_LIMIT));
            setter.accept(limit);
        }
    }

    private static Set<String> collectCteNames(Select select) {
        Set<String> names = new HashSet<>();
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getAlias() != null && item.getAlias().getName() != null) {
                    names.add(strip(item.getAlias().getName()).toLowerCase(Locale.ROOT));
                }
            }
        }
        return names;
    }

    private static String strip(String identifier) {
        return identifier == null ? "" : identifier.replace("\"", "").replace("`", "");
    }

    private final class ExpressionSecurityScanner extends TablesNamesFinder {

        private final String userId;
        private final String sessionId;
        private final Set<String> cteNames;

        private ExpressionSecurityScanner(String userId, String sessionId, Set<String> cteNames) {
            this.userId = userId;
            this.sessionId = sessionId;
            this.cteNames = cteNames;
            init(false);
        }

        void scan(PlainSelect plainSelect) {
            acceptAll(plainSelect);
        }

        private void acceptAll(PlainSelect plainSelect) {
            if (plainSelect.getSelectItems() != null) {
                for (SelectItem<?> item : plainSelect.getSelectItems()) {
                    if (item.getExpression() != null) {
                        item.getExpression().accept(this);
                    }
                }
            }
            if (plainSelect.getWhere() != null) {
                plainSelect.getWhere().accept(this);
            }
            if (plainSelect.getHaving() != null) {
                plainSelect.getHaving().accept(this);
            }
        }

        @Override
        public void visit(Function function) {
            String name = strip(function.getName()).toLowerCase(Locale.ROOT);
            if (FORBIDDEN_FUNCTIONS.contains(name)) {
                throw new IllegalArgumentException("禁止调用函数：" + name);
            }
            super.visit(function);
        }

        @Override
        public void visit(ParenthesedSelect selectBody) {
            if (selectBody.getSelect() != null) {
                rewrite(selectBody.getSelect(), userId, sessionId, cteNames);
            }
        }

        @Override
        public void visit(Table tableName) {
            String name = strip(tableName.getName()).toLowerCase(Locale.ROOT);
            if (!cteNames.contains(name) && !VIEW.equals(name)) {
                throw new IllegalArgumentException("表或视图不在白名单中：" + tableName.getName());
            }
        }
    }
}
