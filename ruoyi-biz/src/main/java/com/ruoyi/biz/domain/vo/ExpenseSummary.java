package com.ruoyi.biz.domain.vo;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 费用查询汇总（数据库聚合结果，任务二：queryExpenses）。
 *
 * <p>条数按筛选条件统计（含已作废历史流水），入账金额合计只算 status=NORMAL，
 * 作废金额不计入实际支出。</p>
 *
 * @author kys
 * @date 2026-12-06
 */
@Data
public class ExpenseSummary {

    /** 匹配筛选条件的记录总数 */
    private Long totalCount;

    /** 匹配筛选条件的实际入账金额合计（仅 NORMAL，不含已作废） */
    private BigDecimal amountTotal;
}
