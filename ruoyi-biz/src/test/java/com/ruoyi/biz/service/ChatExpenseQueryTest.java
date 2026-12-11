package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.Project;
import com.ruoyi.biz.domain.vo.ExpensePage;
import com.ruoyi.biz.domain.vo.ExpenseSummary;
import com.ruoyi.biz.mapper.ExpenseMapper;
import com.ruoyi.biz.service.impl.ExpenseServiceImpl;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.core.domain.entity.SysUser;
import com.ruoyi.common.core.domain.model.LoginUser;
import com.ruoyi.framework.web.service.PermissionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对话费用明细查询（任务二）测试。
 *
 * <p>覆盖：未给月份取当前业务时区本月并回显、跨月/科目/状态筛选、同名课题要求选择、
 * 普通账号越权失败、每页最多 20 条且合计覆盖全部匹配记录。</p>
 *
 * @author kys
 * @date 2026-12-06
 */
class ChatExpenseQueryTest {

    private static final Long PROJECT_ID = 475L;

    private final List<Expense> capturedQueries = new ArrayList<>();
    private final int[] capturedPage = new int[2];
    private final List<Project> projects = new ArrayList<>();
    private ExpensePage pageResult = emptyPage();
    private RuntimeException gateError;
    private boolean canQueryExpenses = true;
    private Expense originExpense;
    private final List<Expense> writtenExpenses = new ArrayList<>();

    @BeforeEach
    void login() {
        SysUser user = new SysUser();
        user.setUserId(90080L);
        user.setUserName("test_res");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new LoginUser(90080L, 101L, user, Set.of()), null));
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void defaultsToCurrentBusinessMonthAndEchoesIt() {
        Project p = project(PROJECT_ID, "TEST-001", "测试课题");
        projects.add(p);
        pageResult = page(1, 20, 0, "0.00", List.of());

        String reply = tools().queryExpenses(PROJECT_ID, null, null, null, null, null);

        Expense q = capturedQueries.get(0);
        YearMonth now = YearMonth.now(ZoneId.systemDefault());
        assertEquals(now.atDay(1).toString(), q.getParams().get("beginExpenseDate"));
        assertEquals(now.atEndOfMonth().toString(), q.getParams().get("endExpenseDate"));
        assertEquals(20, capturedPage[1]);
        assertTrue(reply.contains("月份：" + now), reply);
        assertTrue(reply.contains("共0条"), reply);
        assertTrue(reply.contains("合计0.00元"), reply);
    }

    @Test
    void forwardsMonthCategoryStatusAndPage() {
        projects.add(project(PROJECT_ID, "TEST-001", "测试课题"));
        pageResult = page(2, 20, 21, "1234.56", List.of(expense(99L, "MATERIAL", "NORMAL", "12.34")));

        String reply = tools().queryExpenses(PROJECT_ID, "2026-11", "MATERIAL", "正常", 2, null);

        Expense q = capturedQueries.get(0);
        assertEquals(PROJECT_ID, q.getProjectId());
        assertEquals("MATERIAL", q.getCategory());
        assertEquals("NORMAL", q.getStatus());
        assertEquals("2026-11-01", q.getParams().get("beginExpenseDate"));
        assertEquals("2026-11-30", q.getParams().get("endExpenseDate"));
        assertEquals(2, capturedPage[0]);
        assertEquals(20, capturedPage[1]);
        assertTrue(reply.contains("第2/2页"), reply);
        assertTrue(reply.contains("共21条"), reply);
        assertTrue(reply.contains("合计1234.56元"), reply);
        assertTrue(reply.contains("编号99"), reply);
    }

    @Test
    void numericKeywordResolvesProjectById() {
        projects.add(project(PROJECT_ID, "TEST-001", "测试课题"));

        String reply = tools().queryProject(String.valueOf(PROJECT_ID));

        assertTrue(reply.contains("TEST-001"), reply);
        assertTrue(reply.contains("ID " + PROJECT_ID), reply);
    }

    @Test
    void sameNameProjectsRequireUserChoiceInsteadOfPickingFirst() {
        projects.add(project(475L, "K-001", "同名课题"));
        projects.add(project(476L, "K-002", "同名课题"));

        String reply = tools().queryExpenses(null, null, null, null, null, "同名课题");

        assertTrue(reply.contains("请选择"), reply);
        assertTrue(reply.contains("475"), reply);
        assertTrue(reply.contains("476"), reply);
        assertTrue(capturedQueries.isEmpty(), "同名课题不应擅自查询任一课题费用");
    }

    @Test
    void unauthorizedProjectIsRejectedBeforeQueryingExpenses() {
        gateError = new ServiceException("无权访问");

        String reply = tools().queryExpenses(PROJECT_ID, null, null, null, null, null);

        assertTrue(reply.contains("无权查看"), reply);
        assertTrue(capturedQueries.isEmpty(), "越权课题不应进入费用查询");
    }

    @Test
    void firstPageOfTwentyOneReturnsTwentyRowsButTotalCoversAll() {
        projects.add(project(PROJECT_ID, "TEST-001", "测试课题"));
        List<Expense> rows = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            rows.add(expense((long) i, "MATERIAL", "NORMAL", "100.00"));
        }
        pageResult = page(1, 20, 21, "2100.00", rows);

        String reply = tools().queryExpenses(PROJECT_ID, "2026-12", null, null, 1, null);

        assertEquals(20, pageResult.getRows().size());
        assertTrue(reply.contains("第1/2页"), reply);
        assertTrue(reply.contains("共21条"), reply);
        assertTrue(reply.contains("合计2100.00元"), reply);
        assertTrue(reply.contains("还有 1 条"), reply);
    }

    @Test
    void invalidMonthIsRejectedWithFormatHint() {
        String reply = tools().queryExpenses(PROJECT_ID, "2026-13", null, null, null, null);

        assertTrue(reply.contains("YYYY-MM"), reply);
        assertTrue(capturedQueries.isEmpty());
    }

    @Test
    void allStatusesShowVoidHistoryButPostedTotalOnlyCountsNormal() {
        projects.add(project(PROJECT_ID, "TEST-001", "测试课题"));
        pageResult = page(1, 20, 2, "300.00",
                List.of(expense(201L, "MATERIAL", "NORMAL", "300.00"),
                        expense(202L, "MATERIAL", "VOID", "100.00")));

        String reply = tools().queryExpenses(PROJECT_ID, "2026-12", null, null, 1, null);

        assertNull(capturedQueries.get(0).getStatus(), "未给状态时按全部状态查询");
        assertTrue(reply.contains("共2条"), reply);
        assertTrue(reply.contains("入账合计300.00元（不含已作废）"), reply);
        assertTrue(reply.contains("编号201"), reply);
        assertTrue(reply.contains("编号202"), reply);
        assertTrue(reply.contains("100.00"), "已作废流水明细仍应展示");
    }

    @Test
    void userWithoutExpenseListPermissionCannotQueryExpenses() {
        canQueryExpenses = false;

        String reply = tools().queryExpenses(PROJECT_ID, "2026-08", null, null, 1, null);

        assertTrue(reply.contains("无权查询费用明细"), reply);
        assertTrue(capturedQueries.isEmpty(), "无费用列表权限不应进入费用查询");
    }

    @Test
    void userWithoutExpenseAddPermissionCannotCreateDraft() {
        canQueryExpenses = false;

        String reply = tools().createExpense(PROJECT_ID, "300", "MATERIAL", null, null);

        assertTrue(reply.contains("没有记账权限"), reply);
        assertTrue(capturedQueries.isEmpty(), "无记账权限不应进入费用查询或草稿");
    }

    @Test
    void serviceClampsPageSizeAndComputesOffsetFromSameSummary() {
        ExpenseSummary summary = new ExpenseSummary();
        summary.setTotalCount(21L);
        summary.setAmountTotal(new BigDecimal("2100.00"));
        List<Expense> rows = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            rows.add(expense((long) i, "MATERIAL", "NORMAL", "100.00"));
        }
        int[] offset = new int[1];
        int[] limit = new int[1];
        ExpenseMapper mapper = (ExpenseMapper) Proxy.newProxyInstance(
                ExpenseMapper.class.getClassLoader(), new Class<?>[]{ExpenseMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectExpenseSummary" -> summary;
                    case "selectExpensePage" -> {
                        Expense q = (Expense) args[0];
                        offset[0] = (int) q.getParams().get("offset");
                        limit[0] = (int) q.getParams().get("limit");
                        yield rows;
                    }
                    case "toString" -> "expenseMapper";
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        ExpenseServiceImpl service = service(mapper);

        ExpensePage first = service.queryExpensePage(new Expense(), 1, 50);

        assertEquals(20, first.getPageSize(), "每页最多 20 条");
        assertEquals(20, first.getRows().size());
        assertEquals(21, first.getTotal());
        assertEquals(0, offset[0]);
        assertEquals(20, limit[0]);
        assertEquals(new BigDecimal("2100.00"), first.getAmountTotal());

        service.queryExpensePage(new Expense(), 2, 20);
        assertEquals(20, offset[0]);
        assertEquals(20, limit[0]);
    }

    // ========================================================
    //  改账工具（按流水编号改金额）
    // ========================================================

    @Test
    void modelReceivesCategoryInUpdateToolSchema() {
        var callbacks = MethodToolCallbackProvider.builder().toolObjects(tools()).build().getToolCallbacks();
        var updateTools = java.util.Arrays.stream(callbacks)
                .filter(callback -> "updateExpenseAmount".equals(callback.getToolDefinition().name()))
                .toList();
        assertEquals(1, updateTools.size());
        String schema = updateTools.get(0).getToolDefinition().inputSchema();
        assertTrue(schema.contains("\"expenseId\""), schema);
        assertTrue(schema.contains("\"amount\""), schema);
        assertTrue(schema.contains("\"category\""), schema);
    }

    @Test
    void updateAmountToolGeneratesPreviewCardWithoutWrite() {
        originExpense = expense(1001L, "MATERIAL", "NORMAL", "300.00");
        originExpense.setVersion(3);

        String reply = tools().updateExpenseAmount(1001L, "380", null);

        assertTrue(reply.contains("流水 1001"), reply);
        assertTrue(reply.contains("300.00 元改为 380.00 元"), reply);
        assertTrue(reply.contains("原单作废"), reply);
        assertTrue(writtenExpenses.isEmpty(), "生成卡片不写数据库");
    }

    @Test
    void updateAmountToolAsksForExpenseIdOrAmount() {
        originExpense = expense(1001L, "MATERIAL", "NORMAL", "300.00");

        assertTrue(tools().updateExpenseAmount(null, "380", null).contains("流水编号"));
        assertTrue(tools().updateExpenseAmount(1001L, null, null).contains("新金额"));
    }

    @Test
    void updateAmountToolWithoutPermissionDoesNotCreateCard() {
        originExpense = expense(1001L, "MATERIAL", "NORMAL", "300.00");
        canQueryExpenses = false;

        String reply = tools().updateExpenseAmount(1001L, "380", null);

        assertTrue(reply.contains("没有记账权限"), reply);
        assertTrue(writtenExpenses.isEmpty());
    }

    @Test
    void updateAmountToolRejectsSameAmount() {
        originExpense = expense(1001L, "MATERIAL", "NORMAL", "300.00");

        String reply = tools().updateExpenseAmount(1001L, "300", null);

        assertTrue(reply.contains("无需修改"), reply);
    }

    // ========================================================
    //  fixtures
    // ========================================================

    private ChatTools tools() {
        PermissionService permissionService = new PermissionService() {
            @Override
            public boolean hasPermi(String permission) {
                return canQueryExpenses;
            }
        };
        IExpenseService expenseService = (IExpenseService) Proxy.newProxyInstance(
                IExpenseService.class.getClassLoader(), new Class<?>[]{IExpenseService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "queryExpensePage" -> {
                        capturedQueries.add((Expense) args[0]);
                        capturedPage[0] = (int) args[1];
                        capturedPage[1] = (int) args[2];
                        yield pageResult;
                    }
                    case "selectExpenseById" -> originExpense;
                    case "updateExpenseAmount" -> {
                        writtenExpenses.add(new Expense());
                        Expense saved = new Expense();
                        saved.setExpenseId(3003L);
                        yield saved;
                    }
                    case "toString" -> "expenseService";
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        IProjectService projectService = (IProjectService) Proxy.newProxyInstance(
                IProjectService.class.getClassLoader(), new Class<?>[]{IProjectService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectProjectById" -> {
                        if (gateError != null) {
                            throw gateError;
                        }
                        Long id = (Long) args[0];
                        yield projects.stream().filter(p -> id.equals(p.getProjectId())).findFirst().orElse(null);
                    }
                    case "selectProjectList" -> {
                        Project q = (Project) args[0];
                        yield projects.stream().filter(p ->
                                (q.getProjectNo() != null && q.getProjectNo().equals(p.getProjectNo()))
                                        || (q.getProjectName() != null && p.getProjectName() != null
                                        && p.getProjectName().contains(q.getProjectName()))).toList();
                    }
                    case "toString" -> "projectService";
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        try {
            Constructor<?> constructor = ChatTools.class.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            Class<?>[] types = constructor.getParameterTypes();
            ChatConfirmService confirmService = new ChatConfirmService(new InMemoryRedisCache(),
                    new com.fasterxml.jackson.databind.ObjectMapper(), null, expenseService, permissionService);
            for (int i = 0; i < types.length; i++) {
                if (types[i] == IExpenseService.class) {
                    args[i] = expenseService;
                } else if (types[i] == IProjectService.class) {
                    args[i] = projectService;
                } else if (types[i] == PermissionService.class) {
                    args[i] = permissionService;
                } else if (types[i] == ChatConfirmService.class) {
                    args[i] = confirmService;
                }
            }
            return (ChatTools) constructor.newInstance(args);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ExpenseServiceImpl service(ExpenseMapper mapper) {
        try {
            Constructor<?> constructor = ExpenseServiceImpl.class.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            Class<?>[] types = constructor.getParameterTypes();
            for (int i = 0; i < types.length; i++) {
                if (types[i] == ExpenseMapper.class) {
                    args[i] = mapper;
                }
            }
            return (ExpenseServiceImpl) constructor.newInstance(args);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Project project(Long id, String no, String name) {
        Project p = new Project();
        p.setProjectId(id);
        p.setProjectNo(no);
        p.setProjectName(name);
        p.setLeaderName("测试组长");
        p.setStatus("ACTIVE");
        return p;
    }

    private static Expense expense(Long id, String category, String status, String amount) {
        Expense e = new Expense();
        e.setExpenseId(id);
        e.setProjectId(PROJECT_ID);
        e.setCategory(category);
        e.setStatus(status);
        e.setAmount(new BigDecimal(amount));
        e.setExpenseDate(new Date(1764547200000L));
        return e;
    }

    private static ExpensePage emptyPage() {
        ExpensePage p = new ExpensePage();
        p.setTotal(0);
        p.setAmountTotal(new BigDecimal("0.00"));
        p.setPage(1);
        p.setPageSize(20);
        p.setRows(List.of());
        return p;
    }

    private static ExpensePage page(int page, int size, long total, String amountTotal, List<Expense> rows) {
        ExpensePage p = new ExpensePage();
        p.setPage(page);
        p.setPageSize(size);
        p.setTotal(total);
        p.setAmountTotal(new BigDecimal(amountTotal));
        p.setRows(rows);
        return p;
    }
}
