package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.Approval;
import com.ruoyi.biz.domain.Contract;
import com.ruoyi.biz.domain.CooperativeUnit;
import com.ruoyi.biz.domain.Expense;
import com.ruoyi.biz.domain.Honor;
import com.ruoyi.biz.domain.Notification;
import com.ruoyi.biz.domain.Project;
import com.ruoyi.biz.domain.ProjectMember;
import com.ruoyi.biz.domain.RdWorktimeMonthly;
import com.ruoyi.biz.domain.UserProfile;
import com.ruoyi.biz.domain.vo.ConfirmCard;
import com.ruoyi.biz.domain.vo.DraftResult;
import com.ruoyi.biz.domain.vo.ExpenseDraft;
import com.ruoyi.biz.domain.vo.ExpensePage;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.utils.SecurityUtils;
import com.ruoyi.framework.web.service.PermissionService;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 对话精灵 6 工具函数（任务卡 §三：query_project / query_budget / create_expense(写,需确认) /
 * query_approval / query_alert / query_worktime）
 *
 * <p>所有工具方法返回简洁文本给 LLM（不过度序列化）；数据权限复用各 Service 的 scoped/@DataScope
 * 通道，不裸查 Mapper；create_expense 是写操作，只生成确认卡片（Redis TTL 5min），
 * 用户 POST /biz/chat/confirm approved=true 才落库。</p>
 *
 * <p>工具在 ChatClient 阻塞调用（request 线程）内执行，SecurityUtils ThreadLocal 可用；
 * create_expense 通过 {@link ToolContext} 接收 ChatService 传入的确认卡片持有器（ConfirmCard[]）。</p>
 *
 * @author kys
 * @date 2026-08-15
 */
@Component
@RequiredArgsConstructor
public class ChatTools {

    /** 各查询工具返回行数上限（避免 LLM 上下文过长） */
    private static final int MAX_ROWS = 8;

    private final IProjectService projectService;
    private final IApprovalService approvalService;
    private final INotificationService notificationService;
    private final IRdWorktimeService rdWorktimeService;
    private final IUserProfileService userProfileService;
    private final IContractService contractService;
    private final IHonorService honorService;
    private final ICooperativeUnitService cooperativeUnitService;
    private final IExpenseService expenseService;
    private final ChatConfirmService chatConfirmService;
    private final ChatReportService chatReportService;
    private final PermissionService permissionService;

    // ========================================================
    //  查询工具
    // ========================================================

    /**
     * 按课题名称/编号查询课题（数据权限双通道：researcher 本人相关 / 其余 @DataScope）
     */
    @Tool(description = "按课题名称关键词或课题编号查询课题，返回课题列表（编号/名称/组长/预算总额/余额/状态）。"
            + "参数 keyword 可为课题名称的一部分或完整课题编号。")
    public String queryProject(
            @ToolParam(description = "课题名称关键词或课题编号") String keyword) {
        if (keyword == null || keyword.trim().isEmpty()) {
            return "请提供课题名称或编号关键词";
        }
        String kw = keyword.trim();
        List<Project> list = searchProjects(kw);
        if (list.isEmpty()) {
            return "未找到课题[" + kw + "]";
        }
        StringBuilder sb = new StringBuilder("找到课题 " + list.size() + " 条（展示前 " + Math.min(list.size(), MAX_ROWS) + " 条）：");
        int n = 0;
        for (Project p : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ID ").append(p.getProjectId())
              .append(" | ").append(safe(p.getProjectNo())).append(" | ")
              .append(safe(p.getProjectName())).append(" | 组长：").append(safe(p.getLeaderName()))
              .append(" | 预算总额：").append(p.getBudgetTotal() == null ? "-" : p.getBudgetTotal().toPlainString())
              .append(" | 余额：").append(p.getBudgetBalance() == null ? "-" : p.getBudgetBalance().toPlainString())
              .append(" | 状态：").append(safe(p.getStatus()));
        }
        return sb.toString();
    }

    /**
     * 查询课题成员名单（selectMemberList 内含 scoped 闸门，无权课题直接抛异常）
     */
    @Tool(description = "按课题ID查询课题成员名单（返回姓名/登录账号/部门/角色），参数 projectId=课题ID。"
            + "用户只给课题名称或编号时，先用 query_project 查到课题ID再调用本工具。")
    public String queryProjectMember(
            @ToolParam(description = "课题ID") Long projectId) {
        if (projectId == null) {
            return "请提供课题ID";
        }
        List<ProjectMember> members;
        try {
            members = projectService.selectMemberList(projectId);
        } catch (ServiceException e) {
            return "无权查看该课题或课题不存在";
        }
        if (members == null || members.isEmpty()) {
            return "该课题暂无成员";
        }
        StringBuilder sb = new StringBuilder("课题成员 " + members.size() + " 人：");
        int n = 0;
        for (ProjectMember m : members) {
            if (n++ >= MAX_ROWS) {
                sb.append("\n…（仅展示前 " + MAX_ROWS + " 人）");
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(m.getNickName()))
              .append("（").append(safe(m.getUserName())).append("）")
              .append(" | 部门：").append(safe(m.getDeptName()))
              .append(" | 角色：").append("HOST".equals(m.getRole()) ? "组长" : "成员");
        }
        return sb.toString();
    }

    /**
     * 查询课题经费余额（project.budget_balance / budget_total；过 scoped 闸门）
     */
    @Tool(description = "按课题ID查询经费余额与预算总额（预算余额/预算总额），参数 projectId 为课题ID。")
    public String queryBudget(
            @ToolParam(description = "课题ID") Long projectId) {
        if (projectId == null) {
            return "请提供课题ID";
        }
        try {
            Project p = projectService.selectProjectById(projectId);
            return "课题[" + safe(p.getProjectNo()) + " " + safe(p.getProjectName())
                    + "] 预算总额 " + val(p.getBudgetTotal()) + " 元，余额 "
                    + val(p.getBudgetBalance()) + " 元，状态 " + safe(p.getStatus());
        } catch (ServiceException e) {
            return "无权查看该课题或课题不存在";
        }
    }

    /**
     * 查询课题费用明细（任务二）：复用费用列表的数据范围、筛选口径与 SQL 条件，
     * 汇总按同一范围在数据库计算，每页固定最多 20 条。
     *
     * <p>课题定位二选一：projectId 直接过 scoped 闸门；只给名称/编号时走已授权的
     * {@link IProjectService#selectProjectList} 查询，命中多个（含同名课题）时要求用户选择，
     * 不擅自取第一条。</p>
     */
    @Tool(description = "按课题查询费用明细与合计（分页，每页最多 20 条）。参数 projectId=课题ID（优先）；"
            + "也可用 projectKeyword=课题名称或编号（二者至少给一个）。month=月份 YYYY-MM，省略取本月；"
            + "category=预算科目（如 MATERIAL/材料费，可省略）；status=NORMAL/VOID 或 正常/已作废（可省略）；"
            + "page=页码，从 1 开始（可省略）。返回筛选条件、总条数、实际入账金额合计（不含已作废）和当前页明细"
            + "（记录编号/科目/日期/金额/状态）；状态省略时明细包含已作废历史流水。")
    public String queryExpenses(
            @ToolParam(required = false, description = "课题ID，优先使用") Long projectId,
            @ToolParam(required = false, description = "月份 YYYY-MM，省略取本月") String month,
            @ToolParam(required = false, description = "预算科目编码或名称，可省略") String category,
            @ToolParam(required = false, description = "流水状态 NORMAL/VOID 或 正常/已作废，可省略") String status,
            @ToolParam(required = false, description = "页码，从 1 开始，可省略") Integer page,
            @ToolParam(required = false, description = "课题名称或编号关键词，projectId 为空时使用") String projectKeyword) {
        // 0. 权限：对话入口只校验 biz:alert:notify，费用查询必须再校验 biz:expense:list
        if (permissionService == null || !permissionService.hasPermi("biz:expense:list")) {
            return "无权查询费用明细";
        }
        // 1. 月份：省略取当前业务时区本月，并在结果中回显
        YearMonth ym;
        if (month == null || month.trim().isEmpty()) {
            ym = YearMonth.now(ZoneId.systemDefault());
        } else {
            try {
                ym = YearMonth.parse(month.trim(), DateTimeFormatter.ofPattern("uuuu-MM"));
            } catch (DateTimeParseException e) {
                return "月份格式应为 YYYY-MM，例如 " + YearMonth.now(ZoneId.systemDefault()) + "，请重新提供";
            }
        }

        // 2. 课题：ID 直接过闸门；关键词查询命中多个同名课题时要求用户选择
        Project project;
        try {
            if (projectId != null) {
                project = projectService.selectProjectById(projectId);
            } else if (projectKeyword != null && !projectKeyword.trim().isEmpty()) {
                List<Project> matches = searchProjects(projectKeyword.trim());
                if (matches.isEmpty()) {
                    return "未找到课题[" + projectKeyword.trim() + "]，请确认课题名称或编号";
                }
                if (matches.size() > 1) {
                    StringBuilder sb = new StringBuilder("找到 " + matches.size()
                            + " 个匹配课题，请选择要查询费用的具体课题（同名课题不会自动选择）：");
                    int n = 0;
                    for (Project p : matches) {
                        if (n++ >= MAX_ROWS) {
                            break;
                        }
                        sb.append("\n").append(n).append(". ID ").append(p.getProjectId())
                          .append(" | ").append(safe(p.getProjectNo()))
                          .append(" | ").append(safe(p.getProjectName()))
                          .append(" | 组长：").append(safe(p.getLeaderName()));
                    }
                    return sb.toString();
                }
                project = matches.get(0);
            } else {
                return "请提供课题ID或课题名称（同名课题请提供具体课题ID）";
            }
        } catch (ServiceException e) {
            return "无权查看该课题或课题不存在";
        }

        // 3. 复用费用列表筛选口径：科目/状态/月区间（params.beginExpenseDate/endExpenseDate）
        Expense query = new Expense();
        query.setProjectId(project.getProjectId());
        String categoryCode = resolveCategory(category);
        String statusCode = resolveStatus(status);
        query.setCategory(categoryCode);
        query.setStatus(statusCode);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.atEndOfMonth();
        query.getParams().put("beginExpenseDate", from.toString());
        query.getParams().put("endExpenseDate", to.toString());

        int safePage = page == null || page < 1 ? 1 : page;
        ExpensePage result = expenseService.queryExpensePage(query, safePage, 20);

        // 4. 组装对话结果（只含记录编号/科目/日期/金额/状态）
        String categoryLabel = categoryCode == null ? "全部" : labelOrRaw("budget_category", categoryCode);
        String statusLabel = statusCode == null ? "全部" : labelOrRaw("expense_status", statusCode);
        StringBuilder sb = new StringBuilder("费用明细：课题[")
                .append(safe(project.getProjectNo())).append(" ").append(safe(project.getProjectName())).append("]")
                .append(" | 月份：").append(ym)
                .append(" | 科目：").append(categoryLabel)
                .append(" | 状态：").append(statusLabel)
                .append(" | 第").append(result.getPage()).append("/").append(result.getPages()).append("页")
                .append(" | 共").append(result.getTotal()).append("条")
                .append("，入账合计").append(val(result.getAmountTotal())).append("元（不含已作废）");
        List<Expense> rows = result.getRows();
        if (rows == null || rows.isEmpty()) {
            sb.append("\n本页无费用记录");
            return sb.toString();
        }
        int index = (result.getPage() - 1) * result.getPageSize();
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
        for (Expense e : rows) {
            index++;
            sb.append("\n").append(index).append(". 编号").append(e.getExpenseId())
              .append(" | ").append(labelOrRaw("budget_category", e.getCategory()))
              .append(" | ").append(e.getExpenseDate() == null ? "-" : sdf.format(e.getExpenseDate()))
              .append(" | ").append(val(e.getAmount()))
              .append(" | ").append(labelOrRaw("expense_status", e.getStatus()));
        }
        if (result.getPage() < result.getPages()) {
            sb.append("\n…（还有 ").append(result.getTotal() - (long) result.getPage() * result.getPageSize())
              .append(" 条，可翻页或缩小筛选范围）");
        }
        return sb.toString();
    }

    /**
     * 查询审批状态（approval 表；数据权限：researcher 本人申请 / dept_leader 本室 / 其余全量）
     */
    @Tool(description = "按可选状态查询审批记录列表（返回审批ID/关联资料/申请人/状态/意见），"
            + "参数 status 可省略（省略查全部），取值：PENDING/APPROVED/REJECTED。")
    public String queryApproval(
            @ToolParam(required = false, description = "审批状态（PENDING/APPROVED/REJECTED），可省略") String status) {
        Approval query = new Approval();
        if (status != null && !status.trim().isEmpty()) {
            query.setStatus(status.trim().toUpperCase());
        }
        List<Approval> list = approvalService.selectApprovalList(query);
        if (list == null || list.isEmpty()) {
            return "暂无审批记录";
        }
        StringBuilder sb = new StringBuilder("审批记录 " + list.size() + " 条（展示前 " + Math.min(list.size(), MAX_ROWS) + " 条）：");
        int n = 0;
        for (Approval a : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". 审批ID ").append(a.getApprovalId())
              .append(" | 课题：").append(safe(a.getProjectName()))
              .append(" | 资料：").append(safe(a.getDocFileName()))
              .append(" | 状态：").append(safe(a.getStatus()))
              .append(" | 意见：").append(safe(a.getCommentText()));
        }
        return sb.toString();
    }

    /**
     * 查询我的未读预警通知（receiver_id=me 硬过滤；数据权限 D10）
     */
    @Tool(description = "查询当前用户的未读预警通知列表（返回通知ID/预警标题/类型/级别/内容），无参数。")
    public String queryAlert() {
        Notification query = new Notification();
        query.setStatus("UNREAD");
        List<Notification> list = notificationService.selectMyNotificationList(query);
        if (list == null || list.isEmpty()) {
            return "暂无未读预警";
        }
        StringBuilder sb = new StringBuilder("未读预警 " + list.size() + " 条（展示前 " + Math.min(list.size(), MAX_ROWS) + " 条）：");
        int n = 0;
        for (Notification no : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(no.getAlertTitle()))
              .append(" | 类型：").append(safe(no.getAlertType()))
              .append(" | 级别：").append(safe(no.getAlertLevel()));
        }
        return sb.toString();
    }

    /**
     * 查询研发工时填报（rd_worktime_monthly；数据权限三档 D10，researcher 仅本人）
     */
    @Tool(description = "查询研发工时月度汇总（返回课题/研发人员/月份/当月工时/累计工时），"
            + "参数 month 格式 YYYY-MM 可省略（省略查全部），researcherId 可省略（省略查当前用户可见范围）。")
    public String queryWorktime(
            @ToolParam(required = false, description = "月份，格式 YYYY-MM，可省略") String month,
            @ToolParam(required = false, description = "研发人员ID，可省略") Long researcherId) {
        RdWorktimeMonthly query = new RdWorktimeMonthly();
        if (month != null && !month.trim().isEmpty()) {
            query.setMonth(month.trim());
        }
        if (researcherId != null) {
            query.setResearcherId(researcherId);
        }
        List<RdWorktimeMonthly> list = rdWorktimeService.selectMonthlyList(query);
        if (list == null || list.isEmpty()) {
            return "暂无工时填报记录";
        }
        StringBuilder sb = new StringBuilder("工时填报 " + list.size() + " 条（展示前 " + Math.min(list.size(), MAX_ROWS) + " 条）：");
        int n = 0;
        for (RdWorktimeMonthly w : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". 课题：").append(safe(w.getProjectName()))
              .append(" | 人员：").append(safe(w.getResearcherName()))
              .append(" | 月份：").append(safe(w.getMonth()))
              .append(" | 当月工时：").append(w.getTotalRdHours() == null ? "-" : w.getTotalRdHours().toPlainString())
              .append(" | 累计：").append(w.getCumulativeHours() == null ? "-" : w.getCumulativeHours().toPlainString());
        }
        return sb.toString();
    }

    /**
     * 查询人员信息（sys_user 主表 + 科研档案 LEFT JOIN；@DataScope 三档：
     * data_scope=1 全部 / dept_leader 本部门 / researcher 仅本人）
     */
    @Tool(description = "查询人员信息（返回姓名/登录账号/部门/职称/学历/学位/专业/研究方向/联系方式），"
            + "参数 keyword 为姓名或登录账号关键词，可省略（省略查当前用户数据范围内全部人员）。")
    public String queryUser(
            @ToolParam(required = false, description = "姓名或登录账号关键词，可省略") String keyword) {
        UserProfile query = new UserProfile();
        if (keyword != null && !keyword.trim().isEmpty()) {
            query.setNickName(keyword.trim());
        }
        List<UserProfile> list = userProfileService.selectChatUserList(query);
        if (list == null || list.isEmpty()) {
            return keyword == null || keyword.trim().isEmpty()
                    ? "数据范围内暂无人员" : "未找到人员[" + keyword.trim() + "]";
        }
        StringBuilder sb = new StringBuilder("人员 " + list.size() + " 名（展示前 " + Math.min(list.size(), MAX_ROWS) + " 名）：");
        int n = 0;
        for (UserProfile u : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(u.getNickName()))
              .append("（").append(safe(u.getUserName())).append("）")
              .append(" | 部门：").append(safe(u.getDeptName()))
              .append(" | 职称：").append(safe(u.getTitleLevel()))
              .append(" | 学历：").append(safe(u.getEduLevel()))
              .append(" | 学位：").append(safe(u.getDegree()))
              .append(" | 专业：").append(safe(u.getMajor()))
              .append(" | 研究方向：").append(safe(u.getResearchDirection()))
              .append(" | 电话：").append(safe(firstNonEmpty(u.getPhonenumber(), u.getOfficePhone())));
        }
        return sb.toString();
    }

    /**
     * 查询合同（researcher 本人相关 / 其余全量，Service 内双通道）
     */
    @Tool(description = "按合同名称或编号关键词查询合同列表（返回合同编号/名称/关联课题/对方单位/金额/签订日期/到期日期/状态），"
            + "参数 keyword 可省略（省略查当前用户可见范围内全部合同）。")
    public String queryContract(
            @ToolParam(required = false, description = "合同名称或编号关键词，可省略") String keyword) {
        Contract query = new Contract();
        if (keyword != null && !keyword.trim().isEmpty()) {
            query.setContractName(keyword.trim());
        }
        List<Contract> list = contractService.selectContractList(query);
        if ((list == null || list.isEmpty()) && keyword != null && !keyword.trim().isEmpty()) {
            // 名称没中 → 按编号再试一次
            Contract byNo = new Contract();
            byNo.setContractNo(keyword.trim());
            list = contractService.selectContractList(byNo);
        }
        if (list == null || list.isEmpty()) {
            return keyword == null || keyword.trim().isEmpty() ? "暂无合同" : "未找到合同[" + keyword.trim() + "]";
        }
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
        StringBuilder sb = new StringBuilder("合同 " + list.size() + " 份（展示前 " + Math.min(list.size(), MAX_ROWS) + " 份）：");
        int n = 0;
        for (Contract c : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(c.getContractNo()))
              .append(" | ").append(safe(c.getContractName()))
              .append(" | 课题：").append(safe(c.getProjectName()))
              .append(" | 对方单位：").append(safe(c.getPartyName() != null ? c.getPartyName() : c.getPartyUnitName()))
              .append(" | 金额：").append(c.getAmount() == null ? "-" : c.getAmount().toPlainString())
              .append(" | 签订：").append(c.getSignDate() == null ? "-" : sdf.format(c.getSignDate()))
              .append(" | 到期：").append(c.getExpireDate() == null ? "-" : sdf.format(c.getExpireDate()))
              .append(" | 状态：").append(safe(c.getStatus()));
        }
        return sb.toString();
    }

    /**
     * 查询荣誉（researcher 本人相关+本人录入 / 其余全量，Service 内双通道）
     */
    @Tool(description = "按荣誉名称关键词查询荣誉列表（返回荣誉名称/类型/级别/授予单位/获奖日期/证书编号），"
            + "参数 keyword 可省略（省略查当前用户可见范围内全部荣誉）。")
    public String queryHonor(
            @ToolParam(required = false, description = "荣誉名称关键词，可省略") String keyword) {
        Honor query = new Honor();
        if (keyword != null && !keyword.trim().isEmpty()) {
            query.setHonorName(keyword.trim());
        }
        List<Honor> list = honorService.selectHonorList(query);
        if (list == null || list.isEmpty()) {
            return keyword == null || keyword.trim().isEmpty() ? "暂无荣誉记录" : "未找到荣誉[" + keyword.trim() + "]";
        }
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
        StringBuilder sb = new StringBuilder("荣誉 " + list.size() + " 项（展示前 " + Math.min(list.size(), MAX_ROWS) + " 项）：");
        int n = 0;
        for (Honor h : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(h.getHonorName()))
              .append(" | 类型：").append(safe(h.getHonorType()))
              .append(" | 级别：").append(safe(h.getAwardLevel()))
              .append(" | 授予单位：").append(safe(h.getAwardOrg()))
              .append(" | 获奖日期：").append(h.getAwardDate() == null ? "-" : sdf.format(h.getAwardDate()))
              .append(" | 证书编号：").append(safe(h.getCertificateNo()));
        }
        return sb.toString();
    }

    /**
     * 查询合作单位（全所共享主数据，无数据范围隔离）
     */
    @Tool(description = "按单位名称关键词查询合作单位列表（返回单位名称/内外部类型/公司或学校/联系人/联系电话/擅长领域），"
            + "参数 keyword 可省略（省略查全部合作单位）。")
    public String queryUnit(
            @ToolParam(required = false, description = "单位名称关键词，可省略") String keyword) {
        CooperativeUnit query = new CooperativeUnit();
        if (keyword != null && !keyword.trim().isEmpty()) {
            query.setUnitName(keyword.trim());
        }
        List<CooperativeUnit> list = cooperativeUnitService.selectUnitList(query);
        if (list == null || list.isEmpty()) {
            return keyword == null || keyword.trim().isEmpty() ? "暂无合作单位" : "未找到合作单位[" + keyword.trim() + "]";
        }
        StringBuilder sb = new StringBuilder("合作单位 " + list.size() + " 家（展示前 " + Math.min(list.size(), MAX_ROWS) + " 家）：");
        int n = 0;
        for (CooperativeUnit u : list) {
            if (n++ >= MAX_ROWS) {
                break;
            }
            sb.append("\n").append(n).append(". ").append(safe(u.getUnitName()))
              .append(" | 类型：").append(safe(u.getUnitType()))
              .append(safe(u.getExternalUnitType()).isEmpty() ? "" : "/" + u.getExternalUnitType())
              .append(" | 联系人：").append(safe(u.getContactPerson()))
              .append(" | 电话：").append(safe(u.getContactPhone()))
              .append(" | 擅长领域：").append(safe(u.getExpertise()));
        }
        return sb.toString();
    }

    // ========================================================
    //  文档生成工具（内容由代码模板保证，LLM 只传参）
    // ========================================================

    /**
     * 课题经费执行报告 Excel（预算执行 + 支出明细两个 sheet；数据过 scoped 闸门）
     */
    @Tool(description = "生成课题经费执行报告 Excel 文件（含预算科目执行情况与支出明细），参数 projectId=课题ID。"
            + "生成成功后返回下载路径，请把下载路径原样完整输出给用户，不要改写。")
    public String generateExpenseReport(
            @ToolParam(description = "课题ID") Long projectId) {
        try {
            String url = chatReportService.generateExpenseExcel(projectId);
            return "经费执行报告已生成（Excel），下载路径：" + url;
        } catch (ServiceException e) {
            return "报告生成失败：" + e.getMessage();
        }
    }

    /**
     * 课题综合档案 Word（基本信息 + 成员名单 + 预算科目；数据过 scoped 闸门）
     */
    @Tool(description = "生成课题综合档案 Word 文档（含基本信息/成员名单/预算科目），参数 projectId=课题ID。"
            + "生成成功后返回下载路径，请把下载路径原样完整输出给用户，不要改写。")
    public String generateProjectDoc(
            @ToolParam(description = "课题ID") Long projectId) {
        try {
            String url = chatReportService.generateProjectDocx(projectId);
            return "课题档案已生成（Word），下载路径：" + url;
        } catch (ServiceException e) {
            return "档案生成失败：" + e.getMessage();
        }
    }

    // ========================================================
    //  写工具（需确认卡片，不直接落库）
    // ========================================================

    /**
     * 经费记账（写操作，需确认）：只生成确认卡片（Redis TTL 5min）并回显给用户，
     * 用户 POST /biz/chat/confirm approved=true 才真正调 ExpenseService 记账。
     * 参数（projectId/amount/category）从 LLM 输出解析并原样回显。
     */
    @Tool(description = "为课题记账（经费支出），支持跨轮补全与修改：参数 projectId=课题ID、amount=金额（元）、"
            + "category=预算科目（budget_category 字典，如 设备费/材料费/差旅费 等）、expenseDate=费用日期 yyyy-MM-dd（可省略，默认当天）。"
            + "本工具只更新记账草稿：字段未齐（如缺科目）时返回待补字段并追问，不生成确认卡；"
            + "字段齐备时生成新版本确认卡，之前的确认卡立即失效。重复调用可修改金额/科目/日期。"
            + "用户点击确认卡后才真正记账，请提示用户确认。")
    public String createExpense(
            @ToolParam(required = false, description = "课题ID") Long projectId,
            @ToolParam(required = false, description = "记账金额（元，数字）") String amount,
            @ToolParam(required = false, description = "预算科目（budget_category 字典）") String category,
            @ToolParam(required = false, description = "费用发生日期 yyyy-MM-dd，可省略，默认当天") String expenseDate,
            ToolContext toolContext) {
        try {
            // 对话入口只校验 biz:alert:notify，记账必须再校验 biz:expense:add（与确认执行一致）
            if (permissionService == null || !permissionService.hasPermi("biz:expense:add")) {
                return "记账失败：当前账号没有记账权限";
            }
            String categoryCode = category == null || category.trim().isEmpty() ? null : resolveCategory(category);
            if (category != null && !category.trim().isEmpty() && categoryCode == null) {
                return "改账失败：预算科目不存在，请使用预算科目名称或编码";
            }
            boolean amountProvided = amount != null && !amount.trim().isEmpty();
            BigDecimal amt = amountProvided ? parseAmount(amount) : null;
            // 只改科目时，模型可能用 0 表示“金额保持不变”，按未传金额处理
            if (amt != null && amt.compareTo(BigDecimal.ZERO) == 0 && categoryCode != null) {
                amt = null;
                amountProvided = false;
            }
            if (amountProvided && (amt == null || amt.compareTo(BigDecimal.ZERO) <= 0)) {
                return "改账失败：金额必须为大于 0 的数字";
            }
            DraftResult result = chatConfirmService.updateDraft(SecurityUtils.getUserId(), SecurityUtils.getUsername(),
                    projectId, amt, categoryCode, expenseDate);
            ExpenseDraft draft = result.getDraft();
            String current = "当前草稿：课题[" + safe(draft.getProjectNo()) + " " + safe(draft.getProjectName()) + "]"
                    + " | 金额：" + safe(draft.getAmount())
                    + " | 科目：" + (draft.getCategory() == null ? "未填" : labelOrRaw("budget_category", draft.getCategory()))
                    + " | 日期：" + safe(draft.getExpenseDate());
            if (result.getCard() == null) {
                DraftResult[] draftHolder = readDraftHolder(toolContext);
                if (draftHolder != null) {
                    draftHolder[0] = result;
                }
                return "还缺：" + missingLabels(result.getMissing()) + "，请补充后再确认。" + current;
            }
            ConfirmCard[] holder = readHolder(toolContext);
            if (holder != null) {
                holder[0] = result.getCard();
            }
            DraftResult[] draftHolder = readDraftHolder(toolContext);
            if (draftHolder != null) {
                draftHolder[0] = result;
            }
            return "已生成记账确认卡片（版本 " + result.getCard().getRevision() + "）：" + result.getCard().getSummary()
                    + "。请用户点击确认后执行记账；如需修改金额/科目/日期，请再次调用本工具，旧确认卡会失效。";
        } catch (ServiceException e) {
            return "记账失败：" + e.getMessage();
        }
    }

    public String updateExpenseAmount(Long expenseId, String amount, ToolContext toolContext) {
        return updateExpenseAmount(expenseId, amount, null, toolContext);
    }

    @Tool(description = "按流水编号修改一笔费用的金额或预算科目。expenseId 是流水编号；"
            + "amount 和 category 至少提供一项。用户同时给出新金额和新科目时，必须同时传入两项。"
            + "仅改科目时省略 amount，沿用原金额；仅改金额时省略 category，沿用原科目。"
            + "先生成确认卡，不会直接改账。确认后原单作废并生成新流水；修改草稿须再次调用工具。")
    public String updateExpenseAmount(
            @ToolParam(required = false, description = "费用流水编号") Long expenseId,
            @ToolParam(required = false, description = "新金额（元，数字）") String amount,
            @ToolParam(required = false, description = "新预算科目编码或中文名称") String category,
            ToolContext toolContext) {
        try {
            if (expenseId == null) {
                return "还缺：流水编号，请先查询费用明细拿到要修改的流水编号";
            }
            if ((amount == null || amount.trim().isEmpty()) && (category == null || category.trim().isEmpty())) {
                return "还缺：新金额或新预算科目，请告诉我要修改哪一项";
            }
            if (permissionService == null || !permissionService.hasPermi("biz:expense:add")) {
                return "改账失败：当前账号没有记账权限";
            }
            BigDecimal amt = amount == null || amount.trim().isEmpty() ? null : parseAmount(amount);
            if (amount != null && !amount.trim().isEmpty() && (amt == null || amt.compareTo(BigDecimal.ZERO) <= 0)) {
                return "改账失败：金额必须为大于 0 的数字";
            }
            String categoryCode = category == null || category.trim().isEmpty() ? null : resolveCategory(category);
            if (category != null && !category.trim().isEmpty() && categoryCode == null) {
                return "改账失败：预算科目不存在，请使用预算科目名称或编码";
            }
            DraftResult result = chatConfirmService.updateAmountDraft(SecurityUtils.getUserId(),
                    SecurityUtils.getUsername(), expenseId, amt, categoryCode);
            ConfirmCard[] holder = readHolder(toolContext);
            if (holder != null) {
                holder[0] = result.getCard();
            }
            DraftResult[] draftHolder = readDraftHolder(toolContext);
            if (draftHolder != null) {
                draftHolder[0] = result;
            }
            return "已生成改账确认卡片（版本 " + result.getCard().getRevision() + "）："
                    + result.getCard().getSummary() + "。请用户点击确认；如需再改金额或科目，请再次调用本工具，旧卡会失效。";
        } catch (ServiceException e) {
            return "改账失败：" + e.getMessage();
        }
    }

    @Tool(description = "申请作废一笔已有费用，必须提供明确的费用流水编号和用户给出的作废原因。"
            + "只生成确认卡，确认后作废并保留原流水。修改作废原因时用原流水编号重新调用。")
    public String voidExpense(
            @ToolParam(required = false, description = "要作废的费用流水编号") Long expenseId,
            @ToolParam(required = false, description = "用户给出的作废原因") String reason,
            ToolContext toolContext) {
        if (permissionService == null || !permissionService.hasPermi("biz:expense:void")) {
            return "作废失败：当前账号没有费用作废权限";
        }
        if (expenseId == null || reason == null || reason.isBlank()) {
            return "请提供要作废的流水编号和作废原因";
        }
        try {
            DraftResult result = chatConfirmService.voidExpenseDraft(SecurityUtils.getUserId(),
                    SecurityUtils.getUsername(), expenseId, reason);
            ConfirmCard[] holder = readHolder(toolContext);
            if (holder != null) {
                holder[0] = result.getCard();
            }
            DraftResult[] draftHolder = readDraftHolder(toolContext);
            if (draftHolder != null) {
                draftHolder[0] = result;
            }
            return result.getCard().getSummary() + " 请用户查看确认卡并确认。";
        } catch (ServiceException e) {
            return "作废失败：" + e.getMessage();
        } catch (org.springframework.security.access.AccessDeniedException e) {
            return "作废失败：当前账号没有费用作废权限";
        }
    }

    /** 待补字段的中文提示 */
    private static String missingLabels(List<String> missing) {        if (missing == null || missing.isEmpty()) {
            return "无";
        }
        List<String> labels = new ArrayList<>();
        for (String field : missing) {
            switch (field) {
                case "projectId" -> labels.add("课题");
                case "amount" -> labels.add("金额");
                case "category" -> labels.add("预算科目");
                default -> labels.add(field);
            }
        }
        return String.join("、", labels);
    }

    // ========================================================
    //  私有工具
    // ========================================================

    /** 从 ToolContext 读取确认卡片持有器（ConfirmCard[]，ChatService 注入） */
    private ConfirmCard[] readHolder(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object holder = toolContext.getContext().get(ChatConfirmService.TOOL_CONTEXT_HOLDER_KEY);
        return holder instanceof ConfirmCard[] ? (ConfirmCard[]) holder : null;
    }

    /** 从 ToolContext 读取草稿持有器（DraftResult[]，ChatService 注入） */
    private DraftResult[] readDraftHolder(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object holder = toolContext.getContext().get(ChatConfirmService.TOOL_CONTEXT_DRAFT_KEY);
        return holder instanceof DraftResult[] ? (DraftResult[]) holder : null;
    }

    /**
     * 已授权的课题关键词查询：纯数字先按课题ID精确匹配，再按编号精确匹配，最后按名称模糊匹配并去重。
     * 查询走 {@link IProjectService#selectProjectList}/{@link IProjectService#selectProjectById}，
     * 天然受当前用户数据范围约束。
     */
    private List<Project> searchProjects(String keyword) {
        List<Project> list = new ArrayList<>();
        if (keyword.matches("\\d{1,18}")) {
            try {
                Project byId = projectService.selectProjectById(Long.valueOf(keyword));
                if (byId != null) {
                    list.add(byId);
                }
            } catch (ServiceException ignored) {
                // 不在数据范围内：继续按编号/名称查询，最终统一返回未找到
            }
        }
        Project byNo = new Project();
        byNo.setProjectNo(keyword);
        for (Project p : projectService.selectProjectList(byNo)) {
            if (!containsId(list, p.getProjectId())) {
                list.add(p);
            }
        }
        Project byName = new Project();
        byName.setProjectName(keyword);
        for (Project p : projectService.selectProjectList(byName)) {
            if (!containsId(list, p.getProjectId())) {
                list.add(p);
            }
        }
        return list;
    }

    /** 科目入参归一：已是字典值则原样，名称则翻译为字典值，未知值保留（查询自然为空） */
    private static String resolveCategory(String category) {
        if (category == null || category.trim().isEmpty()) {
            return null;
        }
        String raw = category.trim();
        if ("全部".equals(raw) || "ALL".equalsIgnoreCase(raw)) {
            return null;
        }
        String code = null;
        try {
            code = com.ruoyi.common.utils.DictUtils.getDictValue("budget_category", raw);
        } catch (RuntimeException ignored) {
            // 字典缓存未初始化时按原值兜底（查询自然为空，不把工具调用打挂）
        }
        if (code != null && !code.isEmpty()) {
            return code;
        }
        return raw.toUpperCase(java.util.Locale.ROOT);
    }

    /** 状态入参归一：中文/英文 → NORMAL/VOID；全部 → null */
    private static String resolveStatus(String status) {
        if (status == null || status.trim().isEmpty()) {
            return null;
        }
        String raw = status.trim();
        if ("全部".equals(raw) || "ALL".equalsIgnoreCase(raw)) {
            return null;
        }
        if ("正常".equals(raw)) {
            return "NORMAL";
        }
        if ("已作废".equals(raw) || "作废".equals(raw)) {
            return "VOID";
        }
        return raw.toUpperCase(java.util.Locale.ROOT);
    }

    /** 字典翻译兜底：缓存未命中或未初始化时返回原值，避免详情字段变成空串 */
    private static String labelOrRaw(String dictType, String value) {
        if (value == null) {
            return "-";
        }
        try {
            String label = com.ruoyi.common.utils.DictUtils.getDictLabel(dictType, value);
            return label == null || label.isEmpty() ? value : label;
        } catch (RuntimeException ignored) {
            return value;
        }
    }

    /** 解析 LLM 输出的金额字符串（容忍"1,200元"/"1200.5"等），解析失败返回 null */
    private BigDecimal parseAmount(String s) {
        if (s == null) {
            return null;
        }
        String cleaned = s.replace(",", "").replace("，", "").trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+(\\.\\d+)?").matcher(cleaned);
        if (!m.find()) {
            return null;
        }
        try {
            return new BigDecimal(m.group());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean containsId(List<Project> list, Long id) {
        if (id == null) {
            return false;
        }
        for (Project p : list) {
            if (id.equals(p.getProjectId())) {
                return true;
            }
        }
        return false;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /** 取第一个非空字符串（queryUser 电话展示：手机号优先，无则办公电话） */
    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.trim().isEmpty()) {
            return a;
        }
        return b == null ? "" : b;
    }

    private static String val(BigDecimal v) {
        return v == null ? "-" : v.toPlainString();
    }
}
