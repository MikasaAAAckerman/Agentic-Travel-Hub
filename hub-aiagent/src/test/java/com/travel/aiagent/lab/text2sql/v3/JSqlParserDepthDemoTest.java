package com.travel.aiagent.lab.text2sql.v3;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 专门展示 JSqlParser 4.9 对“4 层嵌套 IN 子查询”复杂 SQL 解析力度的测试类。
 */
@DisplayName("JSqlParser 对前司 4 层嵌套复杂 SQL 解析力度测试")
class JSqlParserDepthDemoTest {

    private static final String LEGACY_NESTED_SQL = """
            select * from exam_user
            where rec_id in (
                select exam_user_id from exam_user_task_score
                where tool_model_index_id in (
                    select id from tool_model_index where tool_model_index_alias_name = '积极性'
                )
                and score > 5.0
                and project_id in (
                    select id from hr_project where project_name = "2026春招"
                )
            )
            """;

    @Test
    @DisplayName("1. 完整拆解 4 层嵌套 IN 子查询：抓出全部 4 张表、所有比较条件、SELECT * 与双引号字面量陷阱")
    void inspectsFourLevelNestedSqlAstStructure() throws Exception {
        Statement stmt = CCJSqlParserUtil.parse(LEGACY_NESTED_SQL);
        assertThat(stmt).isInstanceOf(Select.class);

        // 1) JSqlParser 内置 TablesNamesFinder 穿透 4 层子查询，一口气捞出全部 4 张物理表
        TablesNamesFinder finder = new TablesNamesFinder();
        Set<String> tables = finder.getTables(stmt);
        System.out.println("=== [1] 穿透 4 层嵌套抓出的全部表名 ===");
        System.out.println(tables);
        assertThat(tables).containsExactlyInAnyOrder(
                "exam_user", "exam_user_task_score", "tool_model_index", "hr_project");

        // 2) 手动下钻每一层 PlainSelect，看清 AST 节点粒度（打断点直接点开这些变量即可肉眼观测）
        PlainSelect layer1ExamUser = (PlainSelect) stmt;
        assertThat(layer1ExamUser.getSelectItems().get(0).getExpression()).isInstanceOf(AllColumns.class);
        assertThat(((Table) layer1ExamUser.getFromItem()).getName()).isEqualTo("exam_user");

        // 第 1 层 WHERE: rec_id IN (...)
        InExpression layer1In = (InExpression) layer1ExamUser.getWhere();
        assertThat(((Column) layer1In.getLeftExpression()).getColumnName()).isEqualTo("rec_id");

        // 第 2 层子查询: exam_user_task_score
        PlainSelect layer2Score = (PlainSelect) ((ParenthesedSelect) layer1In.getRightExpression()).getSelect();
        assertThat(((Table) layer2Score.getFromItem()).getName()).isEqualTo("exam_user_task_score");

        // 第 2 层 WHERE 是两个 AND 串起三个条件: (tool_model_index_id IN (...) AND score > 5.0) AND project_id IN (...)
        AndExpression outerAnd = (AndExpression) layer2Score.getWhere();
        AndExpression leftAnd = (AndExpression) outerAnd.getLeftExpression();
        InExpression indexIn = (InExpression) leftAnd.getLeftExpression();
        GreaterThan scoreGt = (GreaterThan) leftAnd.getRightExpression();
        InExpression projectIn = (InExpression) outerAnd.getRightExpression();

        assertThat(((Column) scoreGt.getLeftExpression()).getColumnName()).isEqualTo("score");
        assertThat(scoreGt.getRightExpression().toString()).isEqualTo("5.0");

        // 第 3 层分支 A: tool_model_index
        PlainSelect layer3Index = (PlainSelect) ((ParenthesedSelect) indexIn.getRightExpression()).getSelect();
        EqualsTo aliasEq = (EqualsTo) layer3Index.getWhere();
        assertThat(((Table) layer3Index.getFromItem()).getName()).isEqualTo("tool_model_index");
        assertThat(aliasEq.getRightExpression()).isInstanceOf(StringValue.class);
        assertThat(((StringValue) aliasEq.getRightExpression()).getValue()).isEqualTo("积极性");

        // 第 3 层分支 B: hr_project（注意："2026春招" 使用了双引号，JSqlParser 按 ANSI SQL 解析为 Column 而非 StringValue！）
        PlainSelect layer3Project = (PlainSelect) ((ParenthesedSelect) projectIn.getRightExpression()).getSelect();
        EqualsTo projectEq = (EqualsTo) layer3Project.getWhere();
        assertThat(((Table) layer3Project.getFromItem()).getName()).isEqualTo("hr_project");
        System.out.println("=== [2] 注意双引号 \"2026春招\" 的 AST 类型（PostgreSQL 下会当成列名报错！） ===");
        System.out.println("nodeClass=" + projectEq.getRightExpression().getClass().getSimpleName()
                + ", raw=" + projectEq.getRightExpression());
        assertThat(projectEq.getRightExpression()).isInstanceOf(Column.class);
    }

    @Test
    @DisplayName("2. 演示对 4 层嵌套树每层自动改写注入租户隔离（company_id = 'tenant-100'）")
    void rewritesTenantIsolationIntoEveryNestedSubqueryLayer() throws Exception {
        PlainSelect root = (PlainSelect) CCJSqlParserUtil.parse(LEGACY_NESTED_SQL);
        List<String> rewrittenTables = new ArrayList<>();

        injectTenantRecursively(root, "tenant-100", rewrittenTables);

        String rewrittenSql = root.toString();
        System.out.println("=== [3] 4 层全穿透注入租户隔离后的 AST SQL ===");
        System.out.println(rewrittenSql);

        assertThat(rewrittenTables).containsExactly(
                "exam_user", "exam_user_task_score", "tool_model_index", "hr_project");
        assertThat(rewrittenSql)
                .contains("exam_user.company_id = 'tenant-100'")
                .contains("exam_user_task_score.company_id = 'tenant-100'")
                .contains("tool_model_index.company_id = 'tenant-100'")
                .contains("hr_project.company_id = 'tenant-100'");
    }

    @Test
    @DisplayName("3. 验证项目中的 SqlSecurityGuard 面对这条前司 SQL 与 3 层嵌套白名单视图时的真实表现")
    void verifiesProjectSqlSecurityGuardOnLegacyAndNestedAllowlistedQueries() {
        SqlSecurityGuard guard = new SqlSecurityGuard();

        // A. 直接喂前司原始 SQL：立刻被禁止 SELECT * 拦住
        assertThatThrownBy(() -> guard.validateAndRewrite(LEGACY_NESTED_SQL, "user-a"))
                .hasMessageContaining("SELECT *");

        // B. 验证多层 IN 嵌套白名单视图时，SqlSecurityGuard 是否真的穿透每一层注入 creator_id
        String nestedAllowedSql = """
                SELECT id, company_name FROM v_crm_account_safe
                WHERE id IN (
                    SELECT account_id FROM v_crm_contract_safe
                    WHERE amount_wan > 100
                      AND account_id IN (
                          SELECT id FROM v_crm_account_safe WHERE city = '广州' OR city = '深圳'
                      )
                )
                """;
        SqlSecurityGuard.GuardedSql guarded = guard.validateAndRewrite(nestedAllowedSql, "user-a");
        System.out.println("=== [4] 咱们项目 SqlSecurityGuard 穿透 3 层 IN 子查询重写结果 ===");
        System.out.println(guarded.safeSql());

        assertThat(guarded.safeSql())
                .contains("v_crm_account_safe.creator_id = 'user-a'")
                .contains("v_crm_contract_safe.creator_id = 'user-a'")
                .contains("(city = '广州' OR city = '深圳') AND v_crm_account_safe.creator_id = 'user-a'")
                .contains("LIMIT 50");
    }

    /**
     * 演示 AST 递归穿透：遇到 PlainSelect 给自身 WHERE 包括号注入 company_id，同时递归钻入 WHERE 中嵌套的子查询。
     */
    private static void injectTenantRecursively(PlainSelect ps, String companyId, List<String> visitedTables) {
        if (ps.getFromItem() instanceof Table t) {
            visitedTables.add(t.getName());
            String qualifier = t.getAlias() != null ? t.getAlias().getName() : t.getName();
            EqualsTo tenantFilter = new EqualsTo(
                    new Column(new Table(qualifier), "company_id"),
                    new StringValue(companyId));
            Expression existing = ps.getWhere();
            if (existing != null) {
                drillIntoExpression(existing, companyId, visitedTables);
                ps.setWhere(new AndExpression(new Parenthesis(existing), tenantFilter));
            } else {
                ps.setWhere(tenantFilter);
            }
        }
    }

    private static void drillIntoExpression(Expression expr, String companyId, List<String> visitedTables) {
        if (expr instanceof AndExpression and) {
            drillIntoExpression(and.getLeftExpression(), companyId, visitedTables);
            drillIntoExpression(and.getRightExpression(), companyId, visitedTables);
        } else if (expr instanceof InExpression in && in.getRightExpression() instanceof ParenthesedSelect sub) {
            if (sub.getSelect() instanceof PlainSelect subPs) {
                injectTenantRecursively(subPs, companyId, visitedTables);
            }
        } else if (expr instanceof Parenthesis p) {
            drillIntoExpression(p.getExpression(), companyId, visitedTables);
        } else if (expr instanceof ParenthesedSelect sub && sub.getSelect() instanceof PlainSelect subPs) {
            injectTenantRecursively(subPs, companyId, visitedTables);
        }
    }
}
