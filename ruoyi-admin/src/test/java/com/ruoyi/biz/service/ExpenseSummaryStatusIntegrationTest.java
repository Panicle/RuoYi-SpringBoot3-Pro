package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.vo.ExpenseSummary;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 费用汇总金额口径（任务二收口）：实际入账合计只算 NORMAL，已作废流水在「全部状态」下仍然可见。
 *
 * <p>直接用真实 ExpenseMapper.xml 对开发库执行；独立测试记录（description=ACCEPTANCE-SUMMARY）跑完即删。
 * 运行：mvn -o -B -ntp -pl ruoyi-admin -am test -Dtest=ExpenseSummaryStatusIntegrationTest -Ddm.acceptance=true</p>
 *
 * @author kys
 * @date 2026-12-06
 */
@EnabledIfSystemProperty(named = "dm.acceptance", matches = "true")
class ExpenseSummaryStatusIntegrationTest {

    private static final long PROJECT_ID = 475L;
    private static final long SPLIT_ID = 758L;
    private static final String MARK = "ACCEPTANCE-SUMMARY";
    private static final String BEGIN = "2026-10-01";
    private static final String END = "2026-10-31";
    private static final String SUMMARY = "com.ruoyi.biz.mapper.ExpenseMapper.selectExpenseSummary";
    private static final String PAGE = "com.ruoyi.biz.mapper.ExpenseMapper.selectExpensePage";

    @Test
    void allStatusesShowBothRowsButPostedTotalExcludesVoid() throws Exception {
        PooledDataSource dataSource = new PooledDataSource();
        dataSource.setDriver(System.getProperty("dm.driver", "dm.jdbc.driver.DmDriver"));
        dataSource.setUrl(System.getProperty("dm.url", "jdbc:dm://localhost:5236?schema=RUOYI"));
        dataSource.setUsername(System.getProperty("dm.user", "SYSDBA"));
        dataSource.setPassword(System.getProperty("dm.password", "Ruoyi12345"));

        try (Connection connection = dataSource.getConnection()) {
            deleteMarked(connection);
            insert(connection, new BigDecimal("300.00"), "NORMAL");
            insert(connection, new BigDecimal("100.00"), "VOID");

            SqlSessionFactory factory = sessionFactory(dataSource);
            try (SqlSession session = factory.openSession(true)) {
                // 「全部状态」：两条流水都可见，实际入账合计只有 300 元
                ExpenseSummary all = session.selectOne(SUMMARY, month(null));
                assertEquals(2L, all.getTotalCount(), "全部状态应能看到两条流水");
                assertEquals(0, new BigDecimal("300.00").compareTo(all.getAmountTotal()),
                        "实际入账合计不应包含已作废的 100 元");

                List<Expense> rows = session.selectList(PAGE, month(null));
                assertEquals(2, rows.size(), "明细应包含正常与已作废两条");
                assertTrue(rows.stream().anyMatch(e -> "VOID".equals(e.getStatus())), "已作废流水应可见");

                // 只看正常：1 条、300 元
                ExpenseSummary normal = session.selectOne(SUMMARY, month("NORMAL"));
                assertEquals(1L, normal.getTotalCount());
                assertEquals(0, new BigDecimal("300.00").compareTo(normal.getAmountTotal()));

                // 只看已作废：历史记录可查，但实际入账为 0
                ExpenseSummary voided = session.selectOne(SUMMARY, month("VOID"));
                assertEquals(1L, voided.getTotalCount());
                assertEquals(0, BigDecimal.ZERO.compareTo(voided.getAmountTotal()),
                        "已作废流水不计入实际入账");
            }
        } finally {
            try (Connection connection = dataSource.getConnection()) {
                deleteMarked(connection);
            }
        }
    }

    private static SqlSessionFactory sessionFactory(PooledDataSource dataSource) throws Exception {
        Configuration configuration = new Configuration(
                new Environment("acceptance", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.getTypeAliasRegistry().registerAlias("Expense", Expense.class);
        try (InputStream inputStream = Resources.getResourceAsStream("mapper/biz/ExpenseMapper.xml")) {
            new XMLMapperBuilder(inputStream, configuration, "mapper/biz/ExpenseMapper.xml",
                    configuration.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    private static Expense month(String status) {
        Expense query = new Expense();
        query.setProjectId(PROJECT_ID);
        query.setStatus(status);
        query.getParams().put("beginExpenseDate", BEGIN);
        query.getParams().put("endExpenseDate", END);
        query.getParams().put("dataScope", "");
        query.getParams().put("offset", 0);
        query.getParams().put("limit", 20);
        return query;
    }

    private static void insert(Connection connection, BigDecimal amount, String status) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "insert into expense(project_id,amount,tax_rate,expense_date,category,description,"
                        + "del_flag,create_by,split_id,status,version) values(?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, PROJECT_ID);
            ps.setBigDecimal(2, amount);
            ps.setString(3, "0");
            ps.setDate(4, Date.valueOf("2026-10-10"));
            ps.setString(5, "EQUIPMENT");
            ps.setString(6, MARK);
            ps.setString(7, "0");
            ps.setString(8, "acceptance");
            ps.setLong(9, SPLIT_ID);
            ps.setString(10, status);
            ps.setInt(11, 0);
            ps.executeUpdate();
        }
        connection.commit();
    }

    private static void deleteMarked(Connection connection) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement("delete from expense where description = ?")) {
            ps.setString(1, MARK);
            ps.executeUpdate();
        }
        connection.commit();
    }
}
