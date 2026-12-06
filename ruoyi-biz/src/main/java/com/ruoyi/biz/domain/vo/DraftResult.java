package com.ruoyi.biz.domain.vo;

import lombok.Data;

import java.util.List;

/**
 * 草稿写入结果（任务三）：字段未齐时给出待补字段，齐备时给出新的确认卡。
 *
 * @author kys
 * @date 2026-12-06
 */
@Data
public class DraftResult {

    /** 当前草稿（未齐备时也有，用于回显「当前草稿」） */
    private ExpenseDraft draft;

    /** 待补字段（projectId/amount/category），空表示已齐备 */
    private List<String> missing;

    /** 字段齐备时生成的确认卡；未齐备为 null */
    private ConfirmCard card;

    /** 是否已齐备 */
    public boolean isComplete() {
        return card != null;
    }
}
