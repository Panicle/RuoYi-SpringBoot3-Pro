package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.Alert;
import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.vo.ExpensePage;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

/**
 * 经费记账 Service 接口（记账 / 作废 / 冲销 / 经费预警，任务卡 §3.2 + §3.3）
 *
 * <p>数据权限双通道：列表 researcher 走"本人相关"专用 SQL、其余角色走 @DataScope 注解；
 * 详情与全部写操作过 scoped {@code projectService.selectProjectById} 闸门（researcher 亦须本人相关，决策 D7）。</p>
 *
 * <p>金额一律 BigDecimal 2 位小数 HALF_UP；budget_split 的核减/回冲一律走 @Version 乐观锁（决策 D9）；
 * 支出不就地改历史金额——改 = 作废 + 新增，退款 = 追加负数流水（决策 D8）。</p>
 *
 * @author kys
 * @date 2026-08-14
 */
public interface IExpenseService {

    /**
     * 查询经费流水列表（数据权限双通道）
     */
    List<Expense> selectExpenseList(Expense query);

    /**
     * 对话费用明细分页查询：复用列表的角色分支与筛选口径，汇总（条数/入账金额合计）
     * 由数据库按同一范围计算，明细只返回当前页。
     *
     * @param query    筛选条件（projectId/category/status/日期区间，日期区间放 params）
     * @param page     页码（从 1 开始，小于 1 按 1 处理）
     * @param pageSize 每页条数（最多 20 条）
     * @return 分页结果（含跨页汇总）
     */
    ExpensePage queryExpensePage(Expense query, int page, int pageSize);

    /**
     * 查询流水详情（过 scoped 闸门）
     */
    Expense selectExpenseById(Long expenseId);

    /**
     * 记账（§4.1 核心事务）：参数校验 → scoped 闸门 → 课题状态 → 定位 split → 预算不足校验
     * → INSERT 流水 → 乐观锁核减 split → 重算课题汇总 → 双阈值预警幂等落库
     *
     * @return 落库后的流水（含自增主键与回填的 category）
     */
    Expense insertExpense(Expense expense, String operName);

    /**
     * 编辑记账：仅日期/税率/凭证/说明等非金额字段时就地更新（乐观锁）；金额或科目变更时按决策 D8
     * 作废原单 + 新增新单，历史金额不就地改，并同步核减/回冲 budget_split 与课题汇总。
     *
     * @return 落库后的流水（金额/科目变更时为新单；否则为更新后的原单）
     */
    Expense updateExpense(Expense expense, String operName);

    /**
     * 按原单版本改金额（对话改账）：加载原单 → 数据范围闸门 → 状态与 expectedVersion 校验
     * → 归一金额且不得与原金额相同 → 复用金额变更逻辑（作废原单 + 新增新单 + 预算净变化）。
     *
     * <p>原单在预览后被修改/作废时拒绝；新单的科目、日期、税率、凭证、说明均取自同一次读取的原单。
     * 作废原单的乐观锁更新使用已核对的版本。</p>
     *
     * @param expenseId       原流水编号
     * @param expectedVersion 预览时的原单版本号
     * @param amount          新金额（2 位小数 HALF_UP）
     * @return 落库后的新流水
     */
    Expense updateExpenseAmount(Long expenseId, Integer expectedVersion, BigDecimal amount, String operName);

    /** 按原单版本同时修改金额和预算科目。 */
    Expense updateExpenseAmount(Long expenseId, Integer expectedVersion, BigDecimal amount,
                                String category, String operName);

    /**
     * 作废（§4.2）：原单 status 必须为 NORMAL；status→VOID；同事务回冲 used_amount/balance（乐观锁）、
     * 重算课题汇总、重跑阈值检查（余额回升不删除已有 alert，留阶段9 收敛）
     *
     * @param version 前端回传的流水版本号（为空时以库中版本为准）
     * @return 影响行数
     */
    int voidExpense(Long expenseId, Integer version, String remark, String operName);

    /**
     * 冲销（§4.2）：追加一笔 amount = -|入参| 的 NORMAL 流水，remark 记"冲销 expense_id=x"；
     * 走记账事务的 6-9 步，不做预算不足校验
     *
     * @return 落库后的负数流水
     */
    Expense refundExpense(Long originExpenseId, BigDecimal amount, Date expenseDate,
                          String description, String operName);

    /**
     * 导出（复用列表的数据权限双通道）
     */
    List<Expense> exportExpense(Expense query);

    /**
     * 经费预警列表（§3.3）：alert 表 alert_type='BUDGET'；projectId 非空时限定该课题并过 scoped 闸门，
     * 为空时按调用者数据范围全量（researcher 只看本人相关课题的预警）
     */
    List<Alert> selectAlertList(Long projectId);

    /**
     * 标记预警已处理（§3.3）：status→HANDLED，先过预警所属课题的 scoped 闸门
     *
     * @return 影响行数
     */
    int handleAlert(Long alertId, String operName);
}
