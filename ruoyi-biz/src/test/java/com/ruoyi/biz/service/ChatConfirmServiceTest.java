package com.ruoyi.biz.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.Project;
import com.ruoyi.biz.domain.vo.ConfirmCard;
import com.ruoyi.biz.domain.vo.DraftResult;
import com.ruoyi.biz.domain.vo.ExpenseDraft;
import com.ruoyi.common.core.redis.RedisCache;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.framework.web.service.PermissionService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 记账草稿与确认卡片单测（任务三：跨轮补全、修改、原子确认）。
 *
 * <p>不依赖 LLM、不拉起 Spring 上下文：内存 FakeRedisCache 代替 Redis（比较写入/比较领取为原子实现），
 * JDK 动态 Proxy 充当 {@link IProjectService}/{@link IExpenseService} 替身，用真实 {@link ObjectMapper}
 * 走「草稿写入 → 确认卡 → 原子领取 → 记账回调」完整链路。</p>
 *
 * @author kys
 * @date 2026-12-06
 */
class ChatConfirmServiceTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final Long PROJECT_ID = 1L;
    private static final String CATEGORY = "MATERIAL";
    private static final Long USER_ID = 100L;
    private static final String USERNAME = "tester";
    private static final String DRAFT_KEY = "chat:draft:user:" + USER_ID;

    // ========================================================
    //  跨轮补全与修改
    // ========================================================

    @Test
    void draftWithProjectAndAmountOnlyAsksForCategory() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));

        DraftResult result = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), null, null);

        assertEquals(List.of("category"), result.getMissing(), "缺字段由后端判定：只缺科目");
        assertNull(result.getCard(), "字段未齐不出确认卡");
        assertNull(result.getDraft().getCardId(), "未齐备草稿不得持有确认卡");
        assertTrue(inserted.isEmpty(), "确认前数据库无新增");
    }

    @Test
    void completingDraftIssuesCardAndConfirmInsertsOnce() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));

        DraftResult result = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null);
        ConfirmCard card = result.getCard();
        assertNotNull(card, "字段齐备生成确认卡");
        assertNotNull(card.getConfirmId());
        assertEquals("create_expense", card.getTool());
        assertEquals("300.00", card.getParams().get("amount"), "金额以 String 明文存 params");
        assertEquals(CATEGORY, card.getParams().get("category"));
        assertNotNull(card.getParams().get("expenseDate"), "确认卡明示记账日期");
        assertTrue(inserted.isEmpty(), "确认前零写入");

        Map<String, Object> confirmed = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);

        assertEquals("SUCCESS", confirmed.get("status"));
        assertEquals(Boolean.TRUE, confirmed.get("executed"));
        assertNotNull(confirmed.get("expenseId"));
        assertEquals(1, inserted.size(), "只入库一笔");
        Expense saved = inserted.get(0);
        assertEquals(PROJECT_ID, saved.getProjectId());
        assertEquals(0, new BigDecimal("300.00").compareTo(saved.getAmount()));
        assertEquals(CATEGORY, saved.getCategory());
        assertNotNull(saved.getExpenseDate());
        assertNull(svc.currentDraft(USER_ID), "确认后草稿消费");
    }

    @Test
    void changingAmountInvalidatesOldCardAndOnlyNewCardWrites() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));

        ConfirmCard oldCard = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();
        DraftResult updated = svc.updateDraft(USER_ID, USERNAME, null, new BigDecimal("350"), null, null);
        ConfirmCard newCard = updated.getCard();

        assertNotNull(newCard);
        assertFalse(oldCard.getConfirmId().equals(newCard.getConfirmId()), "修改后生成新卡");
        assertEquals(oldCard.getRevision() + 1, newCard.getRevision(), "草稿版本 +1");
        assertEquals("350.00", newCard.getParams().get("amount"));

        Map<String, Object> stale = svc.execute(oldCard.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);
        assertEquals("INVALID", stale.get("status"), "旧确认卡失效");
        assertTrue(inserted.isEmpty(), "旧卡不得写入");

        Map<String, Object> confirmed = svc.execute(newCard.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);
        assertEquals("SUCCESS", confirmed.get("status"));
        assertEquals(1, inserted.size(), "只入库一笔");
        assertEquals(0, new BigDecimal("350.00").compareTo(inserted.get(0).getAmount()), "入库金额为最新草稿");
    }

    @Test
    void clearedDraftMakesOldCardUnusable() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        svc.clearDraft(USER_ID);

        Map<String, Object> result = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);
        assertEquals("INVALID", result.get("status"));
        assertTrue(inserted.isEmpty());
    }

    // ========================================================
    //  确认分支：取消 / 过期 / 跨用户 / 失败 / 未知
    // ========================================================

    @Test
    void cancelDoesNotInsertAndConsumesDraft() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        Map<String, Object> result = svc.execute(card.getConfirmId(), Boolean.FALSE, USER_ID, USERNAME);

        assertEquals("CANCELLED", result.get("status"));
        assertEquals(Boolean.FALSE, result.get("executed"));
        assertTrue(inserted.isEmpty(), "取消不触发记账");
        assertNull(svc.currentDraft(USER_ID), "取消后草稿丢弃");
    }

    @Test
    void expiredCardIsRejectedWithoutInsert() throws Exception {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();
        expireCard(redis);

        Map<String, Object> result = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);

        assertEquals("EXPIRED", result.get("status"));
        assertTrue(inserted.isEmpty(), "过期卡片不写入");
    }

    @Test
    void otherUserCannotConfirmAndDraftIsPreserved() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        Map<String, Object> result = svc.execute(card.getConfirmId(), Boolean.TRUE, 999L, "other");

        assertEquals("INVALID", result.get("status"), "跨用户确认被拒");
        assertTrue(inserted.isEmpty());
        assertNotNull(svc.currentDraft(USER_ID), "他人确认不得消费本人草稿");
    }

    @Test
    void budgetShortfallOrRevokedAccessAtConfirmDoesNotInsert() {
        for (String message : new String[]{"预算不足：科目MATERIAL剩余可用额 0 元", "无权访问"}) {
            InMemoryRedisCache redis = new InMemoryRedisCache();
            List<Expense> inserted = new ArrayList<>();
            ChatConfirmService svc = service(redis, project(), null,
                    expenseService(inserted, new ServiceException(message)));
            ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

            Map<String, Object> result = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);

            assertEquals("FAILED", result.get("status"), message);
            assertTrue(result.get("message").toString().contains(message.substring(0, 4)));
            assertTrue(inserted.isEmpty(), "明确失败不入库");
            assertNull(svc.currentDraft(USER_ID), "失败即丢弃草稿，避免重复消费");
        }
    }

    @Test
    void unknownFailureTellsUserToCheckLedgerAndRepeatDoesNotWriteAgain() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        AtomicInteger attempts = new AtomicInteger();
        IExpenseService expenses = (IExpenseService) Proxy.newProxyInstance(
                IExpenseService.class.getClassLoader(), new Class<?>[]{IExpenseService.class},
                (proxy, method, args) -> {
                    if (!"insertExpense".equals(method.getName())) {
                        return defaultValue(method.getReturnType());
                    }
                    attempts.incrementAndGet();
                    throw new IllegalStateException("connection reset");
                });
        ChatConfirmService svc = service(redis, project(), null, expenses);
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        Map<String, Object> first = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);
        Map<String, Object> second = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);

        assertEquals("UNKNOWN", first.get("status"), "结果未知时提示先查费用流水");
        assertTrue(first.get("message").toString().contains("费用流水"));
        assertEquals("PROCESSING", second.get("status"), "重复点击不自动重做");
        assertEquals(1, attempts.get(), "同一张卡最多写一次");
    }

    @Test
    void repeatConfirmAfterSuccessReplaysResultWithoutSecondWrite() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        Map<String, Object> first = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);
        Map<String, Object> second = svc.execute(card.getConfirmId(), Boolean.TRUE, USER_ID, USERNAME);

        assertEquals("SUCCESS", first.get("status"));
        assertEquals(Boolean.FALSE, first.get("replayed"), "首次确认是新写入");
        assertEquals("SUCCESS", second.get("status"), "响应丢失后再次询问应能核实结果");
        assertEquals(Boolean.TRUE, second.get("replayed"), "重复点击是结果回放，不是第二次写入");
        assertEquals(first.get("expenseId"), second.get("expenseId"));
        assertEquals(1, inserted.size(), "重复点击只生成一笔费用");
    }

    // ========================================================
    //  并发
    // ========================================================

    @Test
    void concurrentDoubleConfirmInsertsOnce() throws Exception {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> inserted = java.util.Collections.synchronizedList(new ArrayList<>());
        ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
        ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var f1 = pool.submit(() -> { start.await(); return svc.execute(card.getConfirmId(), true, USER_ID, USERNAME); });
            var f2 = pool.submit(() -> { start.await(); return svc.execute(card.getConfirmId(), true, USER_ID, USERNAME); });
            start.countDown();
            Map<String, Object> r1 = f1.get(5, TimeUnit.SECONDS);
            Map<String, Object> r2 = f2.get(5, TimeUnit.SECONDS);

            int freshSuccess = (isFreshSuccess(r1) ? 1 : 0) + (isFreshSuccess(r2) ? 1 : 0);
            assertEquals(1, freshSuccess, "并发双击只有一次真实写入");
            assertEquals(1, inserted.size(), "并发双击只入库一笔");
        } finally {
            pool.shutdownNow();
        }
    }

    /** 只有「新写入」的成功才算一次真实记账；回放结果不重复计数 */
    private static boolean isFreshSuccess(Map<String, Object> result) {
        return "SUCCESS".equals(result.get("status")) && !Boolean.TRUE.equals(result.get("replayed"));
    }

    @Test
    void draftUpdateRacingWithConfirmNeverDoubleWritesOrUsesStaleCard() throws Exception {
        for (int round = 0; round < 40; round++) {
            InMemoryRedisCache redis = new InMemoryRedisCache();
            List<Expense> inserted = java.util.Collections.synchronizedList(new ArrayList<>());
            ChatConfirmService svc = service(redis, project(), null, expenseService(inserted, null));
            ConfirmCard card = svc.updateDraft(USER_ID, USERNAME, PROJECT_ID, new BigDecimal("300"), CATEGORY, null).getCard();

            var pool = Executors.newFixedThreadPool(2);
            try {
                var start = new CountDownLatch(1);
                AtomicReference<Map<String, Object>> confirmResult = new AtomicReference<>();
                AtomicReference<Throwable> updateError = new AtomicReference<>();
                pool.submit(() -> {
                    try {
                        start.await();
                        confirmResult.set(svc.execute(card.getConfirmId(), true, USER_ID, USERNAME));
                    } catch (Throwable t) {
                        updateError.set(t);
                    }
                });
                pool.submit(() -> {
                    try {
                        start.await();
                        svc.updateDraft(USER_ID, USERNAME, null, new BigDecimal("350"), null, null);
                    } catch (ServiceException expected) {
                        // 草稿被确认领取后，写入方按「不存在」重新建草稿或提示重试
                    } catch (Throwable t) {
                        updateError.set(t);
                    }
                });
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

                assertNull(updateError.get(), "并发不应出现未预期异常");
                assertTrue(inserted.size() <= 1, "最多入库一笔");
                if (!inserted.isEmpty()) {
                    assertEquals(0, new BigDecimal("300.00").compareTo(inserted.get(0).getAmount()),
                            "确认只按其领取到的草稿版本快照写入");
                }
                ExpenseDraft after = svc.currentDraft(USER_ID);
                if (after != null) {
                    assertFalse(card.getConfirmId().equals(after.getCardId()),
                            "确认领取后不得再持有同一张卡");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ========================================================
    //  权限与兼容
    // ========================================================

    @Test
    void nonOwnedProjectIsRejectedBeforeDraftIsStored() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        ChatConfirmService svc = service(redis, null, new ServiceException("无权访问"), expenseService(new ArrayList<>(), null));

        ServiceException ex = assertThrows(ServiceException.class,
                () -> svc.createExpenseCard(PROJECT_ID, new BigDecimal("300"), CATEGORY, USER_ID, USERNAME));

        assertTrue(ex.getMessage().contains("无权访问"), "scoped 闸门权限拒绝");
        assertTrue(redis.isEmpty(), "权限拒绝不生成草稿与卡片");
    }

    @Test
    void createExpenseCardStillProducesCardForCompleteInput() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        ChatConfirmService svc = service(redis, project(), null, expenseService(new ArrayList<>(), null));

        ConfirmCard card = svc.createExpenseCard(PROJECT_ID, new BigDecimal("300"), CATEGORY, USER_ID, USERNAME);

        assertNotNull(card.getConfirmId());
        assertEquals("300.00", card.getParams().get("amount"));
        assertNotNull(svc.currentDraft(USER_ID), "草稿与卡片同存一份原子状态");
    }

    // ========================================================
    //  改账草稿与确认（按流水编号改金额）
    // ========================================================

    @Test
    void updateAmountDraft_showsOriginalAndNewAmountAndDoesNotWrite() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        Expense origin = origin(1001L, "300.00", 3);
        ChatConfirmService svc = service(redis, project(), null, updateService(written, origin, null));

        DraftResult result = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380"));

        ConfirmCard card = result.getCard();
        assertNotNull(card, "生成改账确认卡");
        assertEquals("update_expense_amount", card.getTool());
        assertTrue(card.getSummary().contains("流水 1001"), card.getSummary());
        assertTrue(card.getSummary().contains("300.00 元改为 380.00 元"), card.getSummary());
        assertTrue(card.getSummary().contains("原单作废"), card.getSummary());
        assertEquals(1001L, result.getDraft().getExpenseId());
        assertEquals(3, result.getDraft().getExpectedVersion(), "快照保存原单版本");
        assertTrue(written.isEmpty(), "生成卡片不写数据库");
    }

    @Test
    void updateAmountDraft_canChangeCategoryAndShowsBothCategories() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(new ArrayList<>(), origin(1001L, "300.00", 3), null));

        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L,
                new BigDecimal("380"), "EQUIPMENT").getCard();

        assertEquals("EQUIPMENT", card.getParams().get("category"));
        assertTrue(card.getSummary().contains("MATERIAL")
                && card.getSummary().contains("EQUIPMENT")
                && card.getSummary().contains("→"), card.getSummary());
    }

    @Test
    void updateAmountDraft_rejectsSameAmountAndVoidedOrigin() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(new ArrayList<>(), origin(1001L, "300.00", 3), null));

        assertThrows(ServiceException.class,
                () -> svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("300.00")));

        Expense voided = origin(1001L, "300.00", 3);
        voided.setStatus("VOID");
        ChatConfirmService svc2 = service(redis, project(), null,
                updateService(new ArrayList<>(), voided, null));
        assertThrows(ServiceException.class,
                () -> svc2.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")));
    }

    @Test
    void updateAmountCard_modificationInvalidatesPreviousCard() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(written, origin(1001L, "300.00", 3), null));

        ConfirmCard first = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();
        ConfirmCard second = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("390")).getCard();

        assertFalse(first.getConfirmId().equals(second.getConfirmId()));
        Map<String, Object> stale = svc.execute(first.getConfirmId(), true, USER_ID, USERNAME);
        assertEquals("INVALID", stale.get("status"), "修改金额后旧卡失效");
        assertTrue(written.isEmpty());

        Map<String, Object> fresh = svc.execute(second.getConfirmId(), true, USER_ID, USERNAME);
        assertEquals("SUCCESS", fresh.get("status"));
        assertEquals(0, new BigDecimal("390.00").compareTo(written.get(0).getAmount()));
        assertEquals(1, written.size());
    }

    @Test
    void switchingBetweenCreateAndUpdateInvalidatesPreviousCard() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        IExpenseService expenses = updateService(written, origin(1001L, "300.00", 3), null);
        ChatConfirmService svc = service(redis, project(), null, expenses);

        ConfirmCard createCard = svc.createExpenseCard(PROJECT_ID, new BigDecimal("300"), CATEGORY, USER_ID, USERNAME);
        ConfirmCard updateCard = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();

        assertEquals("INVALID", svc.execute(createCard.getConfirmId(), true, USER_ID, USERNAME).get("status"),
                "切换操作后新增卡失效");
        assertEquals("SUCCESS", svc.execute(updateCard.getConfirmId(), true, USER_ID, USERNAME).get("status"));
        assertEquals(1, written.size());
    }

    @Test
    void updateAmountConfirm_revokedPermissionRejectedWithoutWrite() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(written, origin(1001L, "300.00", 3), null), false);
        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();

        Map<String, Object> result = svc.execute(card.getConfirmId(), true, USER_ID, USERNAME);

        assertEquals("REJECTED", result.get("status"));
        assertTrue(written.isEmpty(), "权限撤回不写入");
    }

    @Test
    void updateAmountConfirm_versionConflictFailsWithoutWrite() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(written, origin(1001L, "300.00", 3),
                        new ServiceException("流水已被他人修改，请重新查询后再改账")));
        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();

        Map<String, Object> result = svc.execute(card.getConfirmId(), true, USER_ID, USERNAME);

        assertEquals("FAILED", result.get("status"));
        assertTrue(result.get("message").toString().contains("已被他人修改"));
        assertTrue(written.isEmpty(), "版本冲突不写入");
    }

    @Test
    void updateAmountConfirm_cancelWritesNothing() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(written, origin(1001L, "300.00", 3), null));
        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();

        Map<String, Object> result = svc.execute(card.getConfirmId(), false, USER_ID, USERNAME);

        assertEquals("CANCELLED", result.get("status"));
        assertTrue(written.isEmpty(), "取消零写入");
        assertNull(svc.currentDraft(USER_ID));
    }

    @Test
    void updateAmountConfirm_repeatReturnsSameNewExpenseId() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        List<Expense> written = new ArrayList<>();
        ChatConfirmService svc = service(redis, project(), null,
                updateService(written, origin(1001L, "300.00", 3), null));
        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();

        Map<String, Object> first = svc.execute(card.getConfirmId(), true, USER_ID, USERNAME);
        Map<String, Object> second = svc.execute(card.getConfirmId(), true, USER_ID, USERNAME);

        assertEquals("SUCCESS", first.get("status"));
        assertEquals(1001L, first.get("originExpenseId"), "结果带原流水编号");
        assertEquals(PROJECT_ID, first.get("projectId"), "结果包含新流水所属课题");
        assertEquals(first.get("projectId"), second.get("projectId"), "回放保留所属课题");
        assertEquals(first.get("originExpenseId"), second.get("originExpenseId"), "回放保留原流水编号");
        assertEquals(first.get("expenseId"), second.get("expenseId"), "重复确认返回同一新流水编号");
        assertEquals(Boolean.TRUE, second.get("replayed"));
        assertEquals(1, written.size(), "只执行一次");
    }

    @Test
    void voidPreviewAndReplayOnlyReturnBudgetOnce() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        var calls = new AtomicInteger();
        IExpenseService expenses = (IExpenseService) Proxy.newProxyInstance(IExpenseService.class.getClassLoader(),
                new Class<?>[]{IExpenseService.class}, (p, method, args) -> {
                    if ("selectExpenseById".equals(method.getName())) return origin(1001L, "300.00", 3);
                    if (!"voidExpense".equals(method.getName())) return defaultValue(method.getReturnType());
                    assertEquals(List.of(1001L, 3, "重复登记", USERNAME), java.util.Arrays.asList(args));
                    calls.incrementAndGet();
                    return 1;
                });
        var permissions = new PermissionService() {
            @Override
            public boolean hasPermi(String permission) {
                return "biz:expense:void".equals(permission);
            }
        };
        ChatConfirmService svc = new ChatConfirmService(redis, OBJECT_MAPPER, projectService(project(), null),
                expenses, permissions);
        ConfirmCard first = svc.voidExpenseDraft(USER_ID, USERNAME, 1001L, "录入错误").getCard();
        ConfirmCard current = svc.voidExpenseDraft(USER_ID, USERNAME, 1001L, " 重复登记 ").getCard();
        assertTrue(current.getSummary().contains("1001"));
        assertTrue(current.getSummary().contains("300.00"));
        assertTrue(current.getSummary().contains("重复登记"));
        assertEquals(0, calls.get());
        assertEquals("INVALID", svc.execute(first.getConfirmId(), true, USER_ID, USERNAME).get("status"));
        Map<String, Object> success = svc.execute(current.getConfirmId(), true, USER_ID, USERNAME);
        assertEquals("SUCCESS", success.get("status"));
        assertEquals(1001L, success.get("expenseId"));
        Map<String, Object> replay = svc.execute(current.getConfirmId(), true, USER_ID, USERNAME);
        assertEquals(Boolean.TRUE, replay.get("replayed"));
        assertEquals("VOID_EXPENSE", replay.get("operation"));
        assertEquals(1, calls.get());
    }

    @Test
    void voidConfirmRequiresVoidPermissionEvenWithAddPermission() {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        var calls = new AtomicInteger();
        IExpenseService expenses = (IExpenseService) Proxy.newProxyInstance(IExpenseService.class.getClassLoader(),
                new Class<?>[]{IExpenseService.class}, (p, method, args) -> {
                    if ("selectExpenseById".equals(method.getName())) return origin(1001L, "300.00", 3);
                    if ("voidExpense".equals(method.getName())) return calls.incrementAndGet();
                    return defaultValue(method.getReturnType());
                });
        var permissions = new PermissionService() {
            @Override
            public boolean hasPermi(String permission) {
                return "biz:expense:add".equals(permission);
            }
        };
        ChatConfirmService svc = new ChatConfirmService(redis, OBJECT_MAPPER, projectService(project(), null),
                expenses, permissions);
        ConfirmCard card = svc.voidExpenseDraft(USER_ID, USERNAME, 1001L, "重复登记").getCard();
        assertEquals("REJECTED", svc.execute(card.getConfirmId(), true, USER_ID, USERNAME).get("status"));
        assertEquals(0, calls.get());
    }

    @Test
    void concurrentUpdateConfirmExecutesOnce() throws Exception {
        InMemoryRedisCache redis = new InMemoryRedisCache();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var count = new AtomicInteger();
        IExpenseService expenses = (IExpenseService) Proxy.newProxyInstance(IExpenseService.class.getClassLoader(),
                new Class<?>[]{IExpenseService.class}, (p, method, args) -> {
            if ("selectExpenseById".equals(method.getName())) return origin(1001L, "300.00", 3);
            if (!"updateExpenseAmount".equals(method.getName())) return defaultValue(method.getReturnType());
            count.incrementAndGet(); entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
            Expense saved = new Expense(); saved.setExpenseId(3003L); return saved;
        });
        ChatConfirmService svc = service(redis, project(), null, expenses);
        ConfirmCard card = svc.updateAmountDraft(USER_ID, USERNAME, 1001L, new BigDecimal("380")).getCard();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> svc.execute(card.getConfirmId(), true, USER_ID, USERNAME));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var second = pool.submit(() -> svc.execute(card.getConfirmId(), true, USER_ID, USERNAME));
            try { assertFalse((Boolean) second.get(2, TimeUnit.SECONDS).get("executed")); }
            finally { release.countDown(); }
            assertTrue((Boolean) first.get(3, TimeUnit.SECONDS).get("executed"));
            assertEquals(1, count.get());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    // ========================================================
    //  测试替身
    // ========================================================

    private static Expense origin(Long expenseId, String amount, int version) {
        Expense e = new Expense();
        e.setExpenseId(expenseId);
        e.setProjectId(PROJECT_ID);
        e.setProjectNo("P-TEST-001");
        e.setProjectName("单测课题");
        e.setAmount(new BigDecimal(amount));
        e.setCategory(CATEGORY);
        e.setStatus("NORMAL");
        e.setExpenseDate(new java.util.Date(1764547200000L));
        e.setVersion(version);
        return e;
    }

    /** 改账替身：selectExpenseById 返回原单，updateExpenseAmount 记录并返回新流水 3003 */
    private static IExpenseService updateService(final List<Expense> written, final Expense origin,
                                                 final RuntimeException failure) {
        return (IExpenseService) Proxy.newProxyInstance(
                IExpenseService.class.getClassLoader(),
                new Class<?>[] { IExpenseService.class },
                (proxy, method, args) -> {
                    if ("selectExpenseById".equals(method.getName())) {
                        return origin;
                    }
                    if ("updateExpenseAmount".equals(method.getName())) {
                        if (failure != null) {
                            throw failure;
                        }
                        Expense saved = new Expense();
                        saved.setExpenseId(3003L);
                        saved.setAmount((BigDecimal) args[2]);
                        written.add(saved);
                        return saved;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static ChatConfirmService service(RedisCache redis, Project project, RuntimeException denied,
                                              IExpenseService expenses) {
        return service(redis, project, denied, expenses, true);
    }

    private static ChatConfirmService service(RedisCache redis, Project project, RuntimeException denied,
                                              IExpenseService expenses, boolean canWrite) {
        PermissionService permissions = new PermissionService() {
            @Override
            public boolean hasPermi(String permission) {
                return canWrite;
            }
        };
        return new ChatConfirmService(redis, OBJECT_MAPPER, projectService(project, denied), expenses, permissions);
    }

    private static Project project() {
        Project p = new Project();
        p.setProjectId(PROJECT_ID);
        p.setProjectNo("P-TEST-001");
        p.setProjectName("单测课题");
        return p;
    }

    private static IProjectService projectService(final Project project, final RuntimeException denied) {
        return (IProjectService) Proxy.newProxyInstance(
                IProjectService.class.getClassLoader(),
                new Class<?>[] { IProjectService.class },
                (proxy, method, args) -> {
                    if ("selectProjectById".equals(method.getName())) {
                        if (denied != null) {
                            throw denied;
                        }
                        return project;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static IExpenseService expenseService(final List<Expense> inserted, final RuntimeException failure) {
        return (IExpenseService) Proxy.newProxyInstance(
                IExpenseService.class.getClassLoader(),
                new Class<?>[] { IExpenseService.class },
                (proxy, method, args) -> {
                    if ("insertExpense".equals(method.getName())) {
                        if (failure != null) {
                            throw failure;
                        }
                        Expense incoming = (Expense) args[0];
                        inserted.add(incoming);
                        Expense saved = new Expense();
                        saved.setExpenseId(1001L);
                        saved.setProjectId(incoming.getProjectId());
                        saved.setAmount(incoming.getAmount());
                        saved.setCategory(incoming.getCategory());
                        saved.setCreateBy((String) args[1]);
                        return saved;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static void expireCard(InMemoryRedisCache redis) throws Exception {
        String json = redis.getCacheObject(DRAFT_KEY);
        ExpenseDraft draft = OBJECT_MAPPER.readValue(json, ExpenseDraft.class);
        draft.setCardExpiresAt(System.currentTimeMillis() - 1000);
        redis.setCacheObject(DRAFT_KEY, OBJECT_MAPPER.writeValueAsString(draft), 1800, TimeUnit.SECONDS);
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
        return null;
    }
}
