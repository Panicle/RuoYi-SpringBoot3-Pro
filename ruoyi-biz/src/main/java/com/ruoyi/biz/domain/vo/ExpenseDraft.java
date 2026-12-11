package com.ruoyi.biz.domain.vo;

import lombok.Data;

import java.io.Serializable;

/**
 * 对话记账草稿（任务三：跨轮补全 + 修改 + 确认）。
 *
 * <p>草稿独立于聊天文本，存 Redis 单键 {@code chat:draft:user:{userId}}；
 * 草稿更新、旧确认卡失效和当前版本领取都基于这一份原子状态。</p>
 *
 * @author kys
 * @date 2026-12-06
 */
@Data
public class ExpenseDraft implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 操作类型：新增记账 */
    public static final String OP_CREATE = "CREATE";

    /** 操作类型：按流水改金额 */
    public static final String OP_UPDATE_AMOUNT = "UPDATE_AMOUNT";
    public static final String OP_VOID_EXPENSE = "VOID_EXPENSE";

    /** 草稿ID（同一会话内保持稳定；换课题时重置） */
    private String draftId;

    /** 草稿版本号（每次写入 +1，确认卡只对当前版本有效） */
    private Integer revision;

    /** 归属用户ID */
    private Long userId;

    /** 操作类型：CREATE 新增 / UPDATE_AMOUNT 按流水改金额（旧 Redis 草稿为空时按 CREATE 处理） */
    private String operation;

    /** 作废原因，仅用于作废草稿。 */
    private String voidReason;

    /** 改账目标流水编号（UPDATE_AMOUNT 时保存） */
    private Long expenseId;

    /** 改账预览时的原单版本（确认时原单版本变化必须拒绝） */
    private Integer expectedVersion;

    /** 改账前的原金额（仅展示与预览用） */
    private String originAmount;

    /** 课题ID */
    private Long projectId;

    /** 课题编号（确认卡回显用） */
    private String projectNo;

    /** 课题名称（确认卡回显用） */
    private String projectName;

    /** 金额（明文字符串，2 位小数，避免 JSON 精度丢失） */
    private String amount;

    /** 预算科目（字典值，如 MATERIAL） */
    private String category;

    /** 改账时的原预算科目。 */
    private String originCategory;

    /** 费用发生日期（yyyy-MM-dd，缺省为当前业务时区当天） */
    private String expenseDate;

    /** 当前有效确认卡ID（字段未齐时为 null） */
    private String cardId;

    /** 确认卡对应的草稿版本（与 revision 一致时该卡有效） */
    private Integer cardRevision;

    /** 确认卡过期时间（毫秒时间戳，5 分钟有效期） */
    private Long cardExpiresAt;

    /** 最近更新时间（毫秒时间戳） */
    private Long updatedAt;

    /** 当前操作类型（旧草稿未存 operation 时按 CREATE 处理） */
    public String operationOrDefault() {
        return operation == null || operation.isEmpty() ? OP_CREATE : operation;
    }
}
