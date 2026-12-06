package com.ruoyi.biz.domain.vo;

import com.ruoyi.biz.domain.Expense;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * 对话费用查询分页结果（任务二：queryExpenses）。
 *
 * <p>汇总（条数/入账金额合计）由数据库按与明细相同的范围和筛选条件计算，
 * 明细只返回当前页，避免对话上下文被全量流水撑爆。</p>
 *
 * @author kys
 * @date 2026-12-06
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ExpensePage {

    /** 匹配筛选条件的记录总数（跨页） */
    private long total;

    /** 匹配筛选条件的实际入账金额合计（跨页，仅 NORMAL，不含已作废） */
    private BigDecimal amountTotal;

    /** 当前页码（从 1 开始） */
    private int page;

    /** 每页条数（固定最多 20） */
    private int pageSize;

    /** 当前页明细 */
    private List<Expense> rows;

    /** 总页数（空结果也按 1 页展示） */
    public int getPages() {
        if (pageSize <= 0) {
            return 0;
        }
        return (int) Math.max(1, (total + pageSize - 1) / pageSize);
    }
}
