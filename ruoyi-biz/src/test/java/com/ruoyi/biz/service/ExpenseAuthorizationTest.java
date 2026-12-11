package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.BudgetSplit;
import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.Project;
import com.ruoyi.biz.mapper.AlertMapper;
import com.ruoyi.biz.mapper.BudgetSplitMapper;
import com.ruoyi.biz.mapper.ContractMapper;
import com.ruoyi.biz.mapper.ExpenseMapper;
import com.ruoyi.biz.mapper.ProjectMapper;
import com.ruoyi.biz.service.impl.BudgetSupport;
import com.ruoyi.biz.service.impl.ExpenseServiceImpl;
import com.ruoyi.common.core.domain.entity.SysUser;
import com.ruoyi.common.core.domain.model.LoginUser;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.framework.web.service.PermissionService;
import com.ruoyi.system.service.ISysConfigService;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ExpenseAuthorizationTest {
    @Configuration @EnableMethodSecurity
    static class Config {
        @Bean(name = "ss") PermissionService permissions() { return new PermissionService(); }
        @Bean ExpenseServiceImpl expenses() throws Exception {
            var constructor = ExpenseServiceImpl.class.getConstructors()[0];
            return (ExpenseServiceImpl) constructor.newInstance(new Object[constructor.getParameterCount()]);
        }
        @Bean ChatConfirmService cards() { return new ChatConfirmService(null, null, null, null, null); }
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }
    private void login(String permission) {
        var attributes = new java.util.HashMap<String, Object>();
        jakarta.servlet.http.HttpServletRequest request = (jakarta.servlet.http.HttpServletRequest)
                java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{jakarta.servlet.http.HttpServletRequest.class}, (p, m, a) -> {
                    if (m.getName().equals("setAttribute")) { attributes.put((String) a[0], a[1]); return null; }
                    if (m.getName().equals("getAttribute")) return attributes.get(a[0]);
                    return null;
                });
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        SysUser user = new SysUser(); user.setUserId(10L); user.setUserName("test");
        LoginUser principal = new LoginUser(10L, 1L, user, Set.of(permission));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null));
    }
    @Test void notificationPermissionCannotEnterAccountingServiceOrCreateCards() {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            login("biz:alert:notify");
            assertThrows(AccessDeniedException.class, () -> ctx.getBean(IExpenseService.class).insertExpense(null, "test"));
            assertThrows(AccessDeniedException.class, () -> ctx.getBean(ChatConfirmService.class)
                    .createExpenseCard(null, null, null, 10L, "test"));
            assertThrows(AccessDeniedException.class, () -> ctx.getBean(ChatConfirmService.class)
                    .execute("card", true, 10L, "test"));
        }
    }
    @Test void expensePermissionAndAdminReachBusinessValidationButRevocationDenies() {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            for (String permission : new String[]{"biz:expense:add", "*:*:*"}) {
                login(permission);
                assertThrows(ServiceException.class, () -> ctx.getBean(IExpenseService.class).insertExpense(null, "test"));
            }
            login("biz:alert:notify");
            assertThrows(AccessDeniedException.class, () -> ctx.getBean(IExpenseService.class).insertExpense(null, "test"));
        }
    }

    @Test void updateAmountRequiresExpenseAddPermission() {
        try (var ctx = new AnnotationConfigApplicationContext(Config.class)) {
            login("biz:alert:notify");
            assertThrows(AccessDeniedException.class, () -> ctx.getBean(IExpenseService.class)
                    .updateExpenseAmount(1001L, 3, new BigDecimal("380.00"), "test"));
        }
    }

    // ========================================================
    //  改账（按原单版本）分支
    // ========================================================

    @Test void updateAmountRejectsStaleVersionWithoutWrite() {
        Ledger ledger = new Ledger();
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        ServiceException ex = assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 2, new BigDecimal("380.00"), "test"));

        assertTrue(ex.getMessage().contains("已被他人修改"), ex.getMessage());
        assertEquals(0, ledger.updates.size(), "版本不符不写原单");
        assertTrue(ledger.inserted.isEmpty(), "版本不符不新增流水");
        assertTrue(ledger.splitUpdates.isEmpty(), "版本不符不改预算");
    }

    @Test void updateAmountRejectsVoidedOriginal() {
        Ledger ledger = new Ledger();
        ledger.expense.setStatus("VOID");
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 3, new BigDecimal("380.00"), "test"));
        assertTrue(ledger.inserted.isEmpty());
        assertTrue(ledger.splitUpdates.isEmpty());
    }

    @Test void updateAmountRejectsInvisibleProject() {
        Ledger ledger = new Ledger();
        ExpenseServiceImpl service = ledgerService(ledger, projectService(null, new ServiceException("无权访问")));

        ServiceException ex = assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 3, new BigDecimal("380.00"), "test"));

        assertTrue(ex.getMessage().contains("无权访问"), ex.getMessage());
        assertTrue(ledger.inserted.isEmpty());
        assertTrue(ledger.splitUpdates.isEmpty());
    }

    @Test void updateAmountRejectsInvalidOrUnchangedAmount() {
        for (BigDecimal amount : new BigDecimal[]{null, BigDecimal.ZERO, new BigDecimal("-5"), new BigDecimal("300.00")}) {
            Ledger ledger = new Ledger();
            ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

            assertThrows(ServiceException.class,
                    () -> service.updateExpenseAmount(1001L, 3, amount, "test"), String.valueOf(amount));
            assertEquals(0, ledger.updates.size(), "无写入：" + amount);
            assertTrue(ledger.inserted.isEmpty(), "无新增：" + amount);
            assertTrue(ledger.splitUpdates.isEmpty(), "无预算变动：" + amount);
        }
    }

    @Test void updateAmountVoidsOriginalAndCreatesNewWithNetBudgetIncrease() {
        Ledger ledger = new Ledger();
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        Expense saved = service.updateExpenseAmount(1001L, 3, new BigDecimal("380"), "test");

        assertEquals(2002L, saved.getExpenseId(), "返回新流水");
        assertEquals("VOID", ledger.expense.getStatus(), "原单作废");
        assertEquals(1, ledger.updates.size());
        assertEquals(3, ledger.updates.get(0).getVersion(), "作废更新使用已核对的原单版本");
        assertEquals(1, ledger.inserted.size(), "只新增一笔");
        Expense created = ledger.inserted.get(0);
        assertEquals(0, new BigDecimal("380.00").compareTo(created.getAmount()));
        assertEquals("MATERIAL", created.getCategory(), "科目沿用原单");
        assertEquals("3", created.getTaxRate(), "税率沿用原单");
        assertEquals("测试说明", created.getDescription(), "说明沿用原单");
        assertEquals(ledger.expense.getExpenseDate(), created.getExpenseDate(), "日期沿用原单");
        assertEquals("NORMAL", created.getStatus());
        assertEquals(1, ledger.splitUpdates.size());
        assertEquals(0, new BigDecimal("380.00").compareTo(ledger.splitUpdates.get(0).getUsedAmount()),
                "预算净使用额增加 80.00");
        assertEquals(1, ledger.recalc, "重算课题汇总");
    }

    @Test void updateAmountAndCategoryMovesBudgetBetweenSplits() {
        Ledger ledger = new Ledger();
        ledger.newSplit.setCategory("EQUIPMENT");
        ledger.newSplit.setSplitId(11L);
        ledger.newSplit.setBudgetAmount(new BigDecimal("80000.00"));
        ledger.newSplit.setUsedAmount(new BigDecimal("100.00"));
        ledger.newSplit.setBalance(new BigDecimal("79900.00"));
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        Expense saved = service.updateExpenseAmount(1001L, 3, new BigDecimal("380"), "EQUIPMENT", "test");

        assertEquals(2002L, saved.getExpenseId());
        assertEquals("VOID", ledger.expense.getStatus());
        assertEquals(new BigDecimal("0.00"), ledger.split.getUsedAmount(), "原科目回冲 300");
        assertEquals(new BigDecimal("100000.00"), ledger.split.getBalance());
        assertEquals(new BigDecimal("480.00"), ledger.newSplit.getUsedAmount(), "新科目扣减 380");
        assertEquals(new BigDecimal("79520.00"), ledger.newSplit.getBalance());
        assertEquals("EQUIPMENT", ledger.inserted.get(0).getCategory());
        assertEquals(2, ledger.splitUpdates.size());
    }

    @Test void updateAmountAndCategoryBudgetShortfallWritesNothing() {
        Ledger ledger = new Ledger();
        ledger.newSplit.setCategory("EQUIPMENT");
        ledger.newSplit.setBudgetAmount(new BigDecimal("300.00"));
        ledger.newSplit.setUsedAmount(new BigDecimal("100.00"));
        ledger.newSplit.setBalance(new BigDecimal("200.00"));
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 3, new BigDecimal("380"), "EQUIPMENT", "test"));
        assertEquals("NORMAL", ledger.expense.getStatus());
        assertTrue(ledger.inserted.isEmpty());
        assertTrue(ledger.splitUpdates.isEmpty());
    }

    @Test void updateAmountBudgetShortfallWritesNothing() {
        Ledger ledger = new Ledger();
        ledger.split.setUsedAmount(new BigDecimal("1000.00"));
        ledger.split.setBalance(BigDecimal.ZERO);
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        ServiceException ex = assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 3, new BigDecimal("380.00"), "test"));

        assertTrue(ex.getMessage().contains("预算不足"), ex.getMessage());
        assertEquals(0, ledger.updates.size(), "预算不足不作废原单");
        assertTrue(ledger.inserted.isEmpty(), "预算不足不新增");
        assertTrue(ledger.splitUpdates.isEmpty(), "预算不足不改预算");
    }

    @Test void updateAmountVoidLockFailureWritesNothing() {
        Ledger ledger = new Ledger();
        ledger.voidUpdateMiss = true;
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        assertThrows(ServiceException.class,
                () -> service.updateExpenseAmount(1001L, 3, new BigDecimal("380.00"), "test"));

        assertTrue(ledger.inserted.isEmpty(), "作废乐观锁失败不新增");
        assertTrue(ledger.splitUpdates.isEmpty(), "作废乐观锁失败不改预算");
    }

    @Test void voidPreservesHistoryAndReturnsBudgetOnce() {
        Ledger ledger = new Ledger();
        ExpenseServiceImpl service = ledgerService(ledger, projectService(project(), null));

        assertEquals(1, service.voidExpense(1001L, 3, "重复登记", "test"));
        assertEquals("VOID", ledger.rows.get(1001L).getStatus());
        assertEquals(new BigDecimal("300.00"), ledger.rows.get(1001L).getAmount());
        assertEquals("重复登记", ledger.updates.get(0).getRemark());
        assertTrue(ledger.inserted.isEmpty());
        assertEquals(new BigDecimal("0.00"), ledger.split.getUsedAmount());
        assertEquals(new BigDecimal("100000.00"), ledger.split.getBalance());
        assertThrows(ServiceException.class, () -> service.voidExpense(1001L, 3, "重复登记", "test"));
        assertEquals(1, ledger.splitUpdates.size());
        assertEquals(1, ledger.recalc);
    }

    @Test void voidRejectsStaleVersionOrMissingScopeBeforeWriting() {
        Ledger stale = new Ledger();
        ExpenseServiceImpl service = ledgerService(stale, projectService(project(), null));
        assertThrows(ServiceException.class, () -> service.voidExpense(1001L, 2, "重复登记", "test"));
        assertTrue(stale.updates.isEmpty());
        assertTrue(stale.splitUpdates.isEmpty());

        Ledger denied = new Ledger();
        ExpenseServiceImpl deniedService = ledgerService(denied,
                projectService(project(), new ServiceException("无权访问")));
        assertThrows(ServiceException.class, () -> deniedService.voidExpense(1001L, 3, "重复登记", "test"));
        assertTrue(denied.updates.isEmpty());
        assertTrue(denied.splitUpdates.isEmpty());
    }

    // ========================================================
    //  改账测试替身
    // ========================================================

    /** 内存账本：原单 1001（300 元 MATERIAL v3）+ 预算行（100000/300/99700 v1） */
    static class Ledger {
        final Expense expense = new Expense();
        final BudgetSplit split = new BudgetSplit();
        final BudgetSplit newSplit = new BudgetSplit();
        final Map<Long, Expense> rows = new HashMap<>();
        final List<Expense> updates = new ArrayList<>();
        final List<Expense> inserted = new ArrayList<>();
        final List<BudgetSplit> splitUpdates = new ArrayList<>();
        int recalc;
        boolean voidUpdateMiss;

        Ledger() {
            expense.setExpenseId(1001L);
            expense.setProjectId(1L);
            expense.setAmount(new BigDecimal("300.00"));
            expense.setCategory("MATERIAL");
            expense.setStatus("NORMAL");
            expense.setExpenseDate(new Date(1764547200000L));
            expense.setTaxRate("3");
            expense.setDescription("测试说明");
            expense.setVersion(3);
            rows.put(1001L, expense);

            split.setSplitId(10L);
            split.setProjectId(1L);
            split.setCategory("MATERIAL");
            split.setBudgetAmount(new BigDecimal("100000.00"));
            split.setUsedAmount(new BigDecimal("300.00"));
            split.setBalance(new BigDecimal("99700.00"));
            split.setVersion(1);
        }
    }

    private static Project project() {
        Project p = new Project();
        p.setProjectId(1L);
        p.setProjectNo("P-001");
        p.setProjectName("改账测试课题");
        p.setStatus("ACTIVE");
        return p;
    }

    private static IProjectService projectService(Project project, RuntimeException denied) {
        return (IProjectService) Proxy.newProxyInstance(IProjectService.class.getClassLoader(),
                new Class<?>[]{IProjectService.class}, (proxy, method, args) -> {
                    if ("selectProjectById".equals(method.getName())) {
                        if (denied != null) {
                            throw denied;
                        }
                        return project;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static ExpenseServiceImpl ledgerService(Ledger ledger, IProjectService projects) {
        ExpenseMapper expenseMapper = (ExpenseMapper) Proxy.newProxyInstance(ExpenseMapper.class.getClassLoader(),
                new Class<?>[]{ExpenseMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "selectExpenseById" -> ledger.rows.get((Long) args[0]);
                    case "updateById" -> {
                        Expense update = (Expense) args[0];
                        ledger.updates.add(update);
                        if ("VOID".equals(update.getStatus())) {
                            if (ledger.voidUpdateMiss) {
                                yield 0;
                            }
                            ledger.expense.setStatus("VOID");
                            ledger.expense.setVersion(ledger.expense.getVersion() + 1);
                            yield 1;
                        }
                        yield 1;
                    }
                    case "insert" -> {
                        Expense entity = (Expense) args[0];
                        entity.setExpenseId(2002L);
                        ledger.inserted.add(entity);
                        ledger.rows.put(2002L, entity);
                        yield 1;
                    }
                    case "toString" -> "expenseMapper";
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });

        BudgetSplitMapper splitMapper = (BudgetSplitMapper) Proxy.newProxyInstance(
                BudgetSplitMapper.class.getClassLoader(), new Class<?>[]{BudgetSplitMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectByProjectAndCategory" -> "EQUIPMENT".equals(args[1]) ? ledger.newSplit : ledger.split;
                    case "updateById" -> {
                        BudgetSplit update = (BudgetSplit) args[0];
                        ledger.splitUpdates.add(update);
                        BudgetSplit target = Long.valueOf(11L).equals(update.getSplitId()) ? ledger.newSplit : ledger.split;
                        target.setUsedAmount(update.getUsedAmount());
                        target.setBalance(update.getBalance());
                        yield 1;
                    }
                    case "toString" -> "splitMapper";
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });

        AlertMapper alertMapper = (AlertMapper) Proxy.newProxyInstance(AlertMapper.class.getClassLoader(),
                new Class<?>[]{AlertMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "countPendingBudgetAlert" -> 0;
                    case "insert" -> 1;
                    default -> defaultValue(method.getReturnType());
                });

        IBudgetService budgets = (IBudgetService) Proxy.newProxyInstance(IBudgetService.class.getClassLoader(),
                new Class<?>[]{IBudgetService.class}, (proxy, method, args) -> {
                    if ("recalcProjectBudget".equals(method.getName())) {
                        ledger.recalc++;
                    }
                    return defaultValue(method.getReturnType());
                });

        ISysConfigService configs = (ISysConfigService) Proxy.newProxyInstance(
                ISysConfigService.class.getClassLoader(), new Class<?>[]{ISysConfigService.class},
                (proxy, method, args) -> "selectConfigByKey".equals(method.getName()) ? "false"
                        : defaultValue(method.getReturnType()));

        ContractMapper contracts = (ContractMapper) Proxy.newProxyInstance(ContractMapper.class.getClassLoader(),
                new Class<?>[]{ContractMapper.class}, (proxy, method, args) -> defaultValue(method.getReturnType()));

        ProjectMapper projectMapper = (ProjectMapper) Proxy.newProxyInstance(ProjectMapper.class.getClassLoader(),
                new Class<?>[]{ProjectMapper.class}, (proxy, method, args) -> defaultValue(method.getReturnType()));

        BudgetSupport support = new BudgetSupport(splitMapper, projectMapper);
        try {
            Constructor<?> constructor = ExpenseServiceImpl.class.getConstructors()[0];
            Object[] args = new Object[constructor.getParameterCount()];
            Class<?>[] types = constructor.getParameterTypes();
            for (int i = 0; i < types.length; i++) {
                if (types[i] == ExpenseMapper.class) {
                    args[i] = expenseMapper;
                } else if (types[i] == BudgetSplitMapper.class) {
                    args[i] = splitMapper;
                } else if (types[i] == ContractMapper.class) {
                    args[i] = contracts;
                } else if (types[i] == AlertMapper.class) {
                    args[i] = alertMapper;
                } else if (types[i] == IProjectService.class) {
                    args[i] = projects;
                } else if (types[i] == IBudgetService.class) {
                    args[i] = budgets;
                } else if (types[i] == BudgetSupport.class) {
                    args[i] = support;
                } else if (types[i] == ISysConfigService.class) {
                    args[i] = configs;
                }
            }
            return (ExpenseServiceImpl) constructor.newInstance(args);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }
}
