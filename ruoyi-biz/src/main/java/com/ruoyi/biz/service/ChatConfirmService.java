package com.ruoyi.biz.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.Project;
import com.ruoyi.biz.domain.vo.ConfirmCard;
import com.ruoyi.biz.domain.vo.DraftResult;
import com.ruoyi.biz.domain.vo.ExpenseDraft;
import com.ruoyi.common.core.redis.RedisCache;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.utils.StringUtils;
import com.ruoyi.framework.web.service.PermissionService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 记账草稿与确认卡片服务（任务三：跨轮补全 + 修改 + 原子确认）。
 *
 * <p>草稿独立于聊天文本，存 Redis 单键 {@code chat:draft:user:{userId}}：
 * 草稿更新（版本 +1 并作废旧卡）、旧卡失效与当前版本领取都基于这一份原子状态，
 * 写入用「比较并写入」、领取用「比较并删除」，避免先比较版本再分别领取的竞态。</p>
 *
 * <p>确认只在用户点击确认卡后执行真实记账；服务端从预存状态取草稿版本与不可变金额快照，
 * 同一张卡最多写一次。重复点击、响应丢失或服务重启时，通过结果/处理中标记返回可核实的结果，
 * 客户端不自动重发写操作。</p>
 *
 * @author kys
 * @date 2026-08-15
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatConfirmService {

    /** 确认卡片有效期（5 分钟） */
    private static final long CARD_TTL_MINUTES = 5;

    /** 草稿有效期（30 分钟，每次写入续期） */
    private static final long DRAFT_TTL_MINUTES = 30;

    /** 处理中标记有效期（覆盖一次记账事务的正常耗时） */
    private static final long CLAIM_TTL_SECONDS = 120;

    /** 结果标记有效期（供重复点击与响应丢失后核实结果） */
    private static final long RESULT_TTL_MINUTES = 30;

    /** 草稿 Redis key 前缀（含 user_id 维度） */
    private static final String DRAFT_KEY_PREFIX = "chat:draft:user:";

    /** 处理中标记 key 前缀 */
    private static final String CLAIM_KEY_PREFIX = "chat:confirm:claim:";

    /** 结果标记 key 前缀 */
    private static final String RESULT_KEY_PREFIX = "chat:confirm:result:";

    /** 工具上下文 key：ConfirmCard[] 单元素数组（ChatService 构建 toolContext 传入，ChatTools 写入） */
    public static final String TOOL_CONTEXT_HOLDER_KEY = "confirmCardHolder";

    /** 工具上下文 key：DraftResult[] 单元素数组（ChatTools 写入，ChatService 回填到 /ask 响应） */
    public static final String TOOL_CONTEXT_DRAFT_KEY = "draftHolder";

    /** 草稿写入最大重试次数（并发更新时重新读取再比较写入） */
    private static final int MAX_CAS_ATTEMPTS = 5;

    private final RedisCache redisCache;
    private final ObjectMapper objectMapper;
    private final IProjectService projectService;
    private final IExpenseService expenseService;
    private final PermissionService permissionService;

    // ========================================================
    //  草稿（跨轮补全 / 修改）
    // ========================================================

    /**
     * 写入或更新当前用户的记账草稿：只覆盖本次传入的字段，缺字段由后端判定并返回待补列表，
     * 字段齐备时生成新版本确认卡并作废旧卡。
     *
     * @param projectId   课题ID（可为空，表示沿用草稿已有课题）
     * @param amount      金额（可为空，表示沿用草稿已有金额）
     * @param category    预算科目（可为空，表示沿用草稿已有科目）
     * @param expenseDate 费用发生日期 yyyy-MM-dd（可为空，沿用草稿或默认当天）
     */
    @org.springframework.security.access.prepost.PreAuthorize("@ss.hasPermi('biz:expense:add')")
    public DraftResult updateDraft(Long userId, String username, Long projectId, BigDecimal amount,
                                   String category, String expenseDate) {
        if (userId == null) {
            throw new ServiceException("用户不能为空");
        }
        if (amount != null && amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ServiceException("金额必须大于 0");
        }
        String normalizedDate = normalizeDate(expenseDate);
        // scoped 闸门：无权课题直接拒绝，不进入草稿
        Project project = projectId == null ? null : projectService.selectProjectById(projectId);

        String key = draftKey(userId);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            String currentJson = redisCache.getCacheObject(key);
            ExpenseDraft current = readDraft(currentJson);
            ExpenseDraft next = merge(current, userId, project, amount, category, normalizedDate);
            List<String> missing = missingFields(next);
            long now = System.currentTimeMillis();
            next.setUpdatedAt(now);
            if (missing.isEmpty()) {
                next.setCardId(newId());
                next.setCardRevision(next.getRevision());
                next.setCardExpiresAt(now + TimeUnit.MINUTES.toMillis(CARD_TTL_MINUTES));
            } else {
                // 字段未齐：作废旧卡，避免用半成品草稿确认
                next.setCardId(null);
                next.setCardRevision(null);
                next.setCardExpiresAt(null);
            }
            String nextJson = writeDraft(next);
            int ttlSeconds = (int) TimeUnit.MINUTES.toSeconds(DRAFT_TTL_MINUTES);
            boolean written = currentJson == null
                    ? redisCache.setIfAbsent(key, nextJson, ttlSeconds, TimeUnit.SECONDS)
                    : redisCache.setIfEquals(key, currentJson, nextJson, ttlSeconds, TimeUnit.SECONDS);
            if (written) {
                DraftResult result = new DraftResult();
                result.setDraft(next);
                result.setMissing(missing);
                result.setCard(missing.isEmpty() ? toCard(next, username) : null);
                return result;
            }
        }
        throw new ServiceException("草稿正在被其他操作修改，请重试");
    }

    /**
     * 生成 create_expense 确认卡片（不落库）：字段齐备时等价于一次完整草稿写入。
     */
    @org.springframework.security.access.prepost.PreAuthorize("@ss.hasPermi('biz:expense:add')")
    public ConfirmCard createExpenseCard(Long projectId, BigDecimal amount, String category, Long userId,
                                         String username) {
        if (projectId == null) {
            throw new ServiceException("课题不能为空");
        }
        if (StringUtils.isEmpty(category)) {
            throw new ServiceException("预算科目不能为空");
        }
        DraftResult result = updateDraft(userId, username, projectId, amount, category, null);
        if (result.getCard() == null) {
            throw new ServiceException("草稿字段不完整：" + String.join("、", result.getMissing()));
        }
        return result.getCard();
    }

    /** 读取当前草稿（无则返回 null） */
    public ExpenseDraft currentDraft(Long userId) {
        if (userId == null) {
            return null;
        }
        return readDraft(redisCache.getCacheObject(draftKey(userId)));
    }

    /** 清空草稿并作废当前确认卡（关闭或清空会话时调用） */
    public void clearDraft(Long userId) {
        if (userId == null) {
            return;
        }
        redisCache.deleteObject(draftKey(userId));
    }

    /**
     * 写入改账草稿（按流水编号改金额）：通过受限读入口加载原单，保存原单版本与新金额快照，
     * 生成新版本确认卡并作废旧卡。原单不存在/无权访问/已作废/金额未变化时不出卡。
     */
    @org.springframework.security.access.prepost.PreAuthorize("@ss.hasPermi('biz:expense:add')")
    public DraftResult updateAmountDraft(Long userId, String username, Long expenseId, BigDecimal amount) {
        return updateAmountDraft(userId, username, expenseId, amount, null);
    }

    public DraftResult updateAmountDraft(Long userId, String username, Long expenseId, BigDecimal amount,
                                         String category) {
        if (userId == null) {
            throw new ServiceException("用户不能为空");
        }
        if (expenseId == null) {
            throw new ServiceException("流水编号不能为空");
        }
        if (amount != null && amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ServiceException("金额必须大于 0");
        }
        // 受限读入口：不存在与无权访问同一提示，所属课题走数据范围闸门
        Expense origin = expenseService.selectExpenseById(expenseId);
        if (origin == null) {
            throw new ServiceException("无权访问");
        }
        if ("VOID".equals(origin.getStatus())) {
            throw new ServiceException("已作废的流水不可改账");
        }
        BigDecimal originAmount = (origin.getAmount() == null ? BigDecimal.ZERO : origin.getAmount())
                .setScale(2, java.math.RoundingMode.HALF_UP);
        BigDecimal newAmount = amount == null ? originAmount : amount.setScale(2, java.math.RoundingMode.HALF_UP);
        if (newAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ServiceException("金额必须大于 0");
        }
        String targetCategory = StringUtils.isEmpty(category) ? origin.getCategory() : category.trim();
        if (newAmount.compareTo(originAmount) == 0 && targetCategory.equals(origin.getCategory())) {
            throw new ServiceException("新金额与原金额相同，无需修改");
        }
        if (origin.getVersion() == null) {
            throw new ServiceException("原单版本缺失，请重新查询后再改账");
        }
        if (StringUtils.isEmpty(targetCategory)) {
            throw new ServiceException("预算科目不能为空");
        }
        return saveExistingExpenseDraft(userId, username, origin, newAmount, targetCategory,
                ExpenseDraft.OP_UPDATE_AMOUNT, null);
    }

    @org.springframework.security.access.prepost.PreAuthorize("@ss.hasPermi('biz:expense:void')")
    public DraftResult voidExpenseDraft(Long userId, String username, Long expenseId, String reason) {
        if (userId == null || expenseId == null || expenseId <= 0) {
            throw new ServiceException("请提供有效的流水编号");
        }
        String remark = reason == null ? "" : reason.strip();
        if (remark.isBlank() || remark.length() > 500) {
            throw new ServiceException("作废原因须为 1 到 500 字符");
        }
        Expense origin = expenseService.selectExpenseById(expenseId);
        if (origin == null) {
            throw new ServiceException("无权访问");
        }
        if (!"NORMAL".equals(origin.getStatus())) {
            throw new ServiceException("只有正常流水可以作废");
        }
        if (origin.getVersion() == null || origin.getAmount() == null) {
            throw new ServiceException("流水信息不完整，请重新查询");
        }
        return saveExistingExpenseDraft(userId, username, origin, origin.getAmount(), origin.getCategory(),
                ExpenseDraft.OP_VOID_EXPENSE, remark);
    }

    private DraftResult saveExistingExpenseDraft(Long userId, String username, Expense origin, BigDecimal amount,
                                                  String category, String operation, String voidReason) {
        String key = draftKey(userId);
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            String currentJson = redisCache.getCacheObject(key);
            ExpenseDraft current = readDraft(currentJson);
            ExpenseDraft next = new ExpenseDraft();
            next.setDraftId(current != null && StringUtils.isNotEmpty(current.getDraftId())
                    ? current.getDraftId() : newId());
            next.setRevision((current == null || current.getRevision() == null ? 0 : current.getRevision()) + 1);
            next.setUserId(userId);
            next.setOperation(operation);
            next.setVoidReason(voidReason);
            next.setExpenseId(origin.getExpenseId());
            next.setExpectedVersion(origin.getVersion());
            next.setOriginAmount((origin.getAmount() == null ? BigDecimal.ZERO : origin.getAmount())
                    .setScale(2, RoundingMode.HALF_UP).toPlainString());
            next.setProjectId(origin.getProjectId());
            next.setProjectNo(origin.getProjectNo());
            next.setProjectName(origin.getProjectName());
            next.setAmount(amount.setScale(2, RoundingMode.HALF_UP).toPlainString());
            next.setOriginCategory(origin.getCategory());
            next.setCategory(category);
            next.setExpenseDate(origin.getExpenseDate() == null ? null
                    : new java.text.SimpleDateFormat("yyyy-MM-dd").format(origin.getExpenseDate()));
            long now = System.currentTimeMillis();
            next.setCardId(newId());
            next.setCardRevision(next.getRevision());
            next.setCardExpiresAt(now + TimeUnit.MINUTES.toMillis(CARD_TTL_MINUTES));
            next.setUpdatedAt(now);

            String nextJson = writeDraft(next);
            int ttlSeconds = (int) TimeUnit.MINUTES.toSeconds(DRAFT_TTL_MINUTES);
            boolean written = currentJson == null
                    ? redisCache.setIfAbsent(key, nextJson, ttlSeconds, TimeUnit.SECONDS)
                    : redisCache.setIfEquals(key, currentJson, nextJson, ttlSeconds, TimeUnit.SECONDS);
            if (written) {
                DraftResult result = new DraftResult();
                result.setDraft(next);
                result.setMissing(List.of());
                result.setCard(toCard(next, username));
                return result;
            }
        }
        throw new ServiceException("草稿正在被其他操作修改，请重试");
    }

    // ========================================================
    //  确认（原子领取 + 真实记账）
    // ========================================================

    /**
     * 执行确认回调：approved=true 才真实记账；false 丢弃草稿。
     *
     * <p>返回 {@code status}：SUCCESS（成功，带 expenseId）/ CANCELLED（已取消）/ FAILED（明确失败）/
     * EXPIRED（卡片过期）/ INVALID（卡片不存在或已失效）/ REJECTED（无权确认）/
     * PROCESSING（处理中，结果未知）/ UNKNOWN（结果未知，请先查费用流水）。</p>
     */
    @org.springframework.security.access.prepost.PreAuthorize("@ss.hasPermi('biz:expense:add') || @ss.hasPermi('biz:expense:void')")
    public Map<String, Object> execute(String confirmId, Boolean approved, Long userId, String username) {
        if (StringUtils.isEmpty(confirmId) || userId == null) {
            return result("INVALID", false, "确认卡片不存在或已过期", null);
        }
        // 1. 已有结果：重复点击或响应丢失后再次询问，直接回放结果，不再写库
        Map<String, Object> replay = readResult(userId, confirmId);
        if (replay != null) {
            return canConfirm((String) replay.get("operation")) ? replay
                    : result("REJECTED", false, "无权确认此操作", null);
        }

        // 2. 读取当前草稿状态并校验卡片
        String key = draftKey(userId);
        String json = redisCache.getCacheObject(key);
        ExpenseDraft draft = readDraft(json);
        if (draft == null) {
            return processingOrInvalid(userId, confirmId, "确认卡片不存在或已过期");
        }
        if (!userId.equals(draft.getUserId())) {
            return result("REJECTED", false, "无权确认此操作", null);
        }
        if (!confirmId.equals(draft.getCardId())) {
            return result("INVALID", false, "确认卡片已失效（草稿已更新或不属于当前会话），请使用最新确认卡", null);
        }
        if (draft.getCardExpiresAt() == null || System.currentTimeMillis() > draft.getCardExpiresAt()) {
            return result("EXPIRED", false, "确认卡片已过期，请重新发起记账", null);
        }

        // 3. 原子领取当前版本：草稿更新与确认并发时只有一方生效
        String claimed = redisCache.getAndDeleteIfEquals(key, json);
        if (claimed == null || !claimed.equals(json)) {
            return processingOrInvalid(userId, confirmId, "确认卡片已失效（草稿已更新），请使用最新确认卡");
        }

        if (!Boolean.TRUE.equals(approved)) {
            Map<String, Object> cancelled = result("CANCELLED", false, "已取消该操作", null);
            cancelled.put("operation", draft.operationOrDefault());
            storeResult(userId, confirmId, cancelled);
            return cancelled;
        }

        String operation = draft.operationOrDefault();
        if (!canConfirm(operation)) {
            return result("REJECTED", false, "无权确认此操作", null);
        }

        // 4. 处理中标记：重复点击或响应丢失时提示先查流水，不自动重做
        redisCache.setCacheObject(claimKey(userId, confirmId), String.valueOf(System.currentTimeMillis()),
                (int) CLAIM_TTL_SECONDS, TimeUnit.SECONDS);
        try {
            Map<String, Object> success = executeExpense(draft, username);
            redisCache.deleteObject(claimKey(userId, confirmId));
            storeResult(userId, confirmId, success);
            return success;
        } catch (org.springframework.security.access.AccessDeniedException e) {
            // 权限撤回：拒绝执行，不写入
            redisCache.deleteObject(claimKey(userId, confirmId));
            return result("REJECTED", false, "无权确认此操作", null);
        } catch (ServiceException e) {
            // 明确失败（预算不足/课题状态/权限）：按 D8 语义丢弃，不重试
            redisCache.deleteObject(claimKey(userId, confirmId));
            Map<String, Object> failed = result("FAILED", false, e.getMessage(), null);
            failed.put("operation", operation);
            storeResult(userId, confirmId, failed);
            return failed;
        } catch (Exception e) {
            log.error("确认卡片执行结果未知 confirmId={}", confirmId, e);
            // 结果未知：保留处理中标记，提醒用户先查费用流水
            return result("UNKNOWN", false, "记账结果未知，请先在费用流水确认是否已入账，不要重复提交", null);
        }
    }

    // ========================================================
    //  私有工具
    // ========================================================

    private boolean canConfirm(String operation) {
        String permission = ExpenseDraft.OP_VOID_EXPENSE.equals(operation) ? "biz:expense:void" : "biz:expense:add";
        return permissionService != null && permissionService.hasPermi(permission);
    }

    private Map<String, Object> executeExpense(ExpenseDraft draft, String username) {
        String operation = draft.operationOrDefault();
        Map<String, Object> success;
        switch (operation) {
            case ExpenseDraft.OP_VOID_EXPENSE -> {
                if (draft.getExpectedVersion() == null) {
                    throw new ServiceException("原单版本缺失，请重新发起作废");
                }
                int updated = expenseService.voidExpense(draft.getExpenseId(), draft.getExpectedVersion(),
                        draft.getVoidReason(), username);
                if (updated != 1) {
                    throw new ServiceException("作废未完成，请重新查询流水");
                }
                success = result("SUCCESS", true, "作废成功", draft.getExpenseId());
            }
            case ExpenseDraft.OP_UPDATE_AMOUNT -> {
                Expense saved = expenseService.updateExpenseAmount(draft.getExpenseId(), draft.getExpectedVersion(),
                        new BigDecimal(draft.getAmount()), draft.getCategory(), username);
                success = result("SUCCESS", true, "改账成功", saved.getExpenseId());
                success.put("originExpenseId", draft.getExpenseId());
            }
            case ExpenseDraft.OP_CREATE -> {
                Expense saved = executeCreateExpense(draft, username);
                success = result("SUCCESS", true, "记账成功", saved.getExpenseId());
            }
            default -> throw new ServiceException("确认操作无效");
        }
        success.put("operation", operation);
        success.put("projectId", draft.getProjectId());
        return success;
    }

    /** approved=true 时的真实记账（金额/科目/日期均取草稿快照，确认卡不可篡改） */
    private Expense executeCreateExpense(ExpenseDraft draft, String username) {
        Expense expense = new Expense();
        expense.setProjectId(draft.getProjectId());
        expense.setAmount(new BigDecimal(draft.getAmount()));
        expense.setCategory(draft.getCategory());
        expense.setExpenseDate(parseDate(draft.getExpenseDate()));
        expense.setCreateBy(username);
        // 数据权限/预算校验/乐观锁核减全部走 ExpenseService 既有 9 步事务
        return expenseService.insertExpense(expense, username);
    }

    private ExpenseDraft merge(ExpenseDraft current, Long userId, Project project, BigDecimal amount,
                              String category, String expenseDate) {
        boolean newDraft = current == null
                || ExpenseDraft.OP_VOID_EXPENSE.equals(current.operationOrDefault())
                || (project != null && !project.getProjectId().equals(current.getProjectId()));
        ExpenseDraft next = new ExpenseDraft();
        next.setUserId(userId);
        next.setOperation(ExpenseDraft.OP_CREATE);
        if (newDraft) {
            next.setDraftId(newId());
            next.setRevision(0);
        } else {
            next.setDraftId(current.getDraftId());
            next.setRevision(current.getRevision() == null ? 0 : current.getRevision());
            next.setProjectId(current.getProjectId());
            next.setProjectNo(current.getProjectNo());
            next.setProjectName(current.getProjectName());
            next.setAmount(current.getAmount());
            next.setCategory(current.getCategory());
            next.setExpenseDate(current.getExpenseDate());
        }
        if (project != null) {
            next.setProjectId(project.getProjectId());
            next.setProjectNo(project.getProjectNo());
            next.setProjectName(project.getProjectName());
        }
        if (amount != null) {
            next.setAmount(amount.setScale(2, RoundingMode.HALF_UP).toPlainString());
        }
        if (StringUtils.isNotEmpty(category)) {
            next.setCategory(category.trim());
        }
        if (StringUtils.isNotEmpty(expenseDate)) {
            next.setExpenseDate(expenseDate);
        }
        if (StringUtils.isEmpty(next.getExpenseDate())) {
            // 现有默认记账日期保留：当前业务时区当天
            next.setExpenseDate(LocalDate.now(ZoneId.systemDefault()).toString());
        }
        next.setRevision(next.getRevision() + 1);
        return next;
    }

    /** 缺字段由后端判定：课题、金额、科目三项缺一不可 */
    private static List<String> missingFields(ExpenseDraft draft) {
        List<String> missing = new ArrayList<>();
        if (draft.getProjectId() == null) {
            missing.add("projectId");
        }
        if (StringUtils.isEmpty(draft.getAmount())) {
            missing.add("amount");
        }
        if (StringUtils.isEmpty(draft.getCategory())) {
            missing.add("category");
        }
        return missing;
    }

    private ConfirmCard toCard(ExpenseDraft draft, String username) {
        boolean updateAmount = ExpenseDraft.OP_UPDATE_AMOUNT.equals(draft.operationOrDefault());
        boolean voidExpense = ExpenseDraft.OP_VOID_EXPENSE.equals(draft.operationOrDefault());
        Map<String, Object> params = new HashMap<>();
        params.put("amount", draft.getAmount());
        params.put("category", draft.getCategory());
        if (updateAmount) {
            params.put("originCategory", draft.getOriginCategory());
        }
        params.put("expenseDate", draft.getExpenseDate());
        params.put("operation", draft.operationOrDefault());
        params.put("projectId", draft.getProjectId());
        if (updateAmount || voidExpense) {
            params.put("expenseId", draft.getExpenseId());
            params.put("originAmount", draft.getOriginAmount());
        }

        ConfirmCard card = new ConfirmCard();
        card.setConfirmId(draft.getCardId());
        card.setTool(voidExpense ? "void_expense" : updateAmount ? "update_expense_amount" : "create_expense");
        boolean categoryChanged = updateAmount
                && !safe(draft.getOriginCategory()).equals(safe(draft.getCategory()));
        String originCategory = categoryLabel(draft.getOriginCategory());
        String targetCategory = categoryLabel(draft.getCategory());
        card.setSummary(voidExpense
                ? "作废流水 " + draft.getExpenseId() + "，金额 " + draft.getAmount() + " 元（科目："
                        + targetCategory + "）。作废原因：" + draft.getVoidReason()
                        + "。确认后回冲预算并保留原流水。"
                : updateAmount
                ? "流水 " + draft.getExpenseId() + "：" + safe(draft.getOriginAmount()) + " 元改为 "
                        + draft.getAmount() + " 元；确认后原单作废并生成一笔新流水（课题["
                        + safe(draft.getProjectNo()) + " " + safe(draft.getProjectName()) + "]，科目："
                        + (categoryChanged ? originCategory + " → " + targetCategory : targetCategory) + "）"
                : "为课题[" + safe(draft.getProjectNo()) + " " + safe(draft.getProjectName())
                        + "]记账 " + draft.getAmount() + " 元（科目：" + targetCategory
                        + "，日期：" + safe(draft.getExpenseDate()) + "）");
        card.setParams(params);
        card.setExpireAt(new Date(draft.getCardExpiresAt()));
        card.setCreateBy(username);
        card.setDraftId(draft.getDraftId());
        card.setRevision(draft.getRevision());
        return card;
    }

    /** 预算科目编码转中文名称；字典缓存不可用时回退编码 */
    private static String categoryLabel(String code) {
        if (StringUtils.isEmpty(code)) {
            return "";
        }
        try {
            String label = com.ruoyi.common.utils.DictUtils.getDictLabel("budget_category", code);
            return StringUtils.isEmpty(label) ? code : label;
        } catch (RuntimeException ignored) {
            return code;
        }
    }

    private ExpenseDraft readDraft(String json) {
        if (StringUtils.isEmpty(json)) {
            return null;
        }
        try {
            return objectMapper.readValue(json, ExpenseDraft.class);
        } catch (Exception e) {
            log.warn("记账草稿解析失败：{}", e.getMessage());
            return null;
        }
    }

    private String writeDraft(ExpenseDraft draft) {
        try {
            return objectMapper.writeValueAsString(draft);
        } catch (Exception e) {
            throw new ServiceException("草稿保存失败，请重试");
        }
    }

    private Map<String, Object> readResult(Long userId, String confirmId) {
        String json = redisCache.getCacheObject(resultKey(userId, confirmId));
        if (StringUtils.isEmpty(json)) {
            return null;
        }
        try {
            StoredResult stored = objectMapper.readValue(json, StoredResult.class);
            Map<String, Object> replay = result(stored.getStatus(), stored.isExecuted(), stored.getMessage(),
                    stored.getExpenseId());
            if (stored.getProjectId() != null) {
                replay.put("projectId", stored.getProjectId());
            }
            if (stored.getOriginExpenseId() != null) {
                replay.put("originExpenseId", stored.getOriginExpenseId());
            }
            if (stored.getOperation() != null) {
                replay.put("operation", stored.getOperation());
            }
            // 回放标记：前端据此区分「新写入」与「重复点击/响应丢失后的结果核实」
            replay.put("replayed", Boolean.TRUE);
            return replay;
        } catch (Exception e) {
            log.warn("确认结果标记解析失败 confirmId={}: {}", confirmId, e.getMessage());
            return null;
        }
    }

    private void storeResult(Long userId, String confirmId, Map<String, Object> value) {
        StoredResult stored = new StoredResult();
        stored.setStatus(String.valueOf(value.get("status")));
        stored.setExecuted(Boolean.TRUE.equals(value.get("executed")));
        stored.setMessage(String.valueOf(value.get("message")));
        stored.setExpenseId(value.get("expenseId") == null ? null : ((Number) value.get("expenseId")).longValue());
        stored.setProjectId((Long) value.get("projectId"));
        stored.setOriginExpenseId((Long) value.get("originExpenseId"));
        stored.setOperation((String) value.get("operation"));
        try {
            redisCache.setCacheObject(resultKey(userId, confirmId), objectMapper.writeValueAsString(stored),
                    (int) TimeUnit.MINUTES.toSeconds(RESULT_TTL_MINUTES), TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("确认结果标记写入失败 confirmId={}: {}", confirmId, e.getMessage());
        }
    }

    /** 状态缺失时区分「处理中」与「卡片不存在/已失效」 */
    private Map<String, Object> processingOrInvalid(Long userId, String confirmId, String invalidMessage) {
        if (redisCache.hasKey(claimKey(userId, confirmId))) {
            return result("PROCESSING", false, "该确认正在处理中，请先查费用流水确认结果，不要重复提交", null);
        }
        return result("INVALID", false, invalidMessage, null);
    }

    private static String normalizeDate(String expenseDate) {
        if (StringUtils.isEmpty(expenseDate)) {
            return null;
        }
        String trimmed = expenseDate.trim();
        try {
            LocalDate.parse(trimmed);
            return trimmed;
        } catch (Exception e) {
            throw new ServiceException("费用日期格式应为 yyyy-MM-dd");
        }
    }

    private static Date parseDate(String value) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd").parse(value);
        } catch (Exception e) {
            throw new ServiceException("费用日期格式应为 yyyy-MM-dd");
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String draftKey(Long userId) {
        return DRAFT_KEY_PREFIX + userId;
    }

    private static String claimKey(Long userId, String confirmId) {
        return CLAIM_KEY_PREFIX + userId + ":" + confirmId;
    }

    private static String resultKey(Long userId, String confirmId) {
        return RESULT_KEY_PREFIX + userId + ":" + confirmId;
    }

    private static Map<String, Object> result(String status, boolean executed, String message, Long expenseId) {
        Map<String, Object> map = new HashMap<>();
        map.put("status", status);
        map.put("executed", executed);
        map.put("message", message);
        map.put("replayed", Boolean.FALSE);
        if (expenseId != null) {
            map.put("expenseId", expenseId);
        }
        return map;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /** 结果标记（供重复点击与响应丢失后核实结果） */
    @Data
    static class StoredResult {
        private String status;
        private boolean executed;
        private String message;
        private Long expenseId;
        private Long projectId;
        private Long originExpenseId;
        private String operation;
    }
}
