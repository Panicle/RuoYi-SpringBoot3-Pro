package com.ruoyi.biz.service;

import com.ruoyi.biz.domain.vo.ChatReply;
import com.ruoyi.biz.domain.vo.ChatSessionMessage;
import com.ruoyi.biz.domain.vo.ConfirmCard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 对话精灵编排服务（任务卡 §三.8 / D8：ChatClient + 6 工具函数 + LLM 未配置降级）
 *
 * <p>LLM 接入：通过 {@link ObjectProvider}<{@link ChatModel}> 弱注入——应用配置
 * {@code spring.ai.model.chat=openai} 且 api-key 非空时才有 ChatModel Bean；
 * 未配置（降级模式）时 Provider 为空，/ask 直接返回友好提示"对话精灵未配置 LLM"，
 * 绝不抛异常堆栈（任务卡 D8）。</p>
 *
 * <p>会话上下文：每次 /ask 读写 Redis（ChatSessionService，TTL 7 天），
 * 历史消息作为前缀随 prompt 回传给 LLM 实现多轮上下文。</p>
 *
 * @author kys
 * @date 2026-08-15
 */
@Slf4j
@Service
public class ChatService {

    /** 系统提示词：限定助手只做提供的工具能力，不编造 */
    private static final String SYSTEM_PROMPT = "你是科研管理平台的对话精灵助手。"
            + "你只能使用提供的工具函数查询和操作平台数据，工具包括："
            + "queryProject（查课题，返回含课题ID）、queryProjectMember（按课题ID查成员名单）、"
            + "queryBudget（查课题经费余额）、createExpense（新增记账草稿：可跨轮补全与修改，需用户确认）、"
            + "updateExpenseAmount（按流水编号修改已有费用的金额或预算科目，生成改账草稿，需用户确认）、"
            + "voidExpense（按流水编号作废一笔费用并保留历史，生成确认卡，需用户确认）、"
            + "queryExpenses（按课题/月份/科目/状态分页查询费用明细与合计）、"
            + "queryApproval（查审批）、queryAlert（查我的未读预警）、queryWorktime（查研发工时）、"
            + "queryUser（查人员信息：姓名/部门/职称/学历/研究方向/联系方式）、"
            + "queryContract（查合同）、queryHonor（查荣誉）、queryUnit（查合作单位）、"
            + "generateExpenseReport（生成课题经费执行报告 Excel）、generateProjectDoc（生成课题综合档案 Word）。"
            + "规则：不要编造任何数据，用户询问数据时先调用对应工具；"
            + "需要课题ID的工具（成员/经费/文档生成），用户只给课题名称或编号时先用 queryProject 查到课题ID再调用；"
            + "生成文档类工具返回的下载路径必须原样完整输出，不要改写或省略；"
            + "createExpense 是写操作，只更新记账草稿：字段未齐（如缺预算科目）时按工具返回的待补字段向用户追问，"
            + "不要自行编造课题、金额或科目；字段齐备后工具会返回确认卡片，请提示用户点击确认；"
            + "只要用户的消息涉及新增记账或修改新增记账草稿，就必须在本轮调用 createExpense"
            + "（带上已确认的全部字段），不能只回复文字；"
            + "修改已有费用（改账）必须调用 updateExpenseAmount，不要用 createExpense，且需要明确的流水编号；"
            + "改账同时指定新金额和新科目时必须将两项一起传入；只改科目时省略金额（或传 0），沿用原金额；"
            + "修改改账草稿时再次调用 updateExpenseAmount，旧确认卡自动失效；"
            + "明确请求作废已有流水时调用 voidExpense，必须取得流水编号和用户给出的作废原因；"
            + "字段缺失就追问。修改作废原因时用同一流水编号再次调用 voidExpense；"
            + "绝不能在未调用工具的情况下声称「已生成/已更新确认卡片」或编造卡片版本号；"
            + "确认状态以工具结果为准，只能确认最新一张卡；"
            + "回答使用简洁中文。";

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final ChatTools chatTools;
    private final ChatSessionService chatSessionService;

    public ChatService(ObjectProvider<ChatModel> chatModelProvider, ChatTools chatTools,
                       ChatSessionService chatSessionService) {
        this.chatModelProvider = chatModelProvider;
        this.chatTools = chatTools;
        this.chatSessionService = chatSessionService;
    }

    /**
     * 对话（/biz/chat/ask 入口）：
     * LLM 未配置 → 友好降级提示；配置后 → 会话历史 + 当前消息 + 6 工具调用。
     *
     * @return ChatReply（configured=false 表示降级模式）
     */
    public ChatReply ask(String message, Long userId, String username) {
        if (!StringUtils.hasText(message)) {
            return ChatReply.degraded("请输入要咨询的内容");
        }
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            // D8：key 未配置 → 友好提示，绝不 500 堆栈
            return ChatReply.degraded("对话精灵未配置 LLM，请联系管理员配置 LLM 服务后使用");
        }
        try {
            ChatClient chatClient = ChatClient.builder(chatModel)
                    .defaultSystem(SYSTEM_PROMPT)
                    .build();

            // 会话历史（前缀回传实现多轮上下文）
            List<Message> history = toSpringAiMessages(chatSessionService.getHistory(userId));

            // 确认卡片持有器（create_expense 工具写入，本方法提取回填 reply.confirmCard）
            ConfirmCard[] holder = new ConfirmCard[1];
            // 草稿持有器（create_expense 工具写入，本方法提取回填 reply.draft/missingFields）
            com.ruoyi.biz.domain.vo.DraftResult[] draftHolder = new com.ruoyi.biz.domain.vo.DraftResult[1];
            Map<String, Object> toolContext = new HashMap<>();
            toolContext.put(ChatConfirmService.TOOL_CONTEXT_HOLDER_KEY, holder);
            toolContext.put(ChatConfirmService.TOOL_CONTEXT_DRAFT_KEY, draftHolder);

            String reply = chatClient.prompt()
                    .messages(history)
                    .user(message)
                    .tools(chatTools)
                    .toolContext(toolContext)
                    .call()
                    .content();

            // 落会话上下文（user + assistant 各一条）
            chatSessionService.append(userId, "user", message);
            chatSessionService.append(userId, "assistant", reply == null ? "" : reply);

            ConfirmCard card = holder[0];
            List<String> toolCalls = card != null ? java.util.List.of("create_expense") : null;
            com.ruoyi.biz.domain.vo.DraftResult draftResult = draftHolder[0];
            return ChatReply.ok(reply == null ? "" : reply, toolCalls, card,
                    draftResult == null ? null : draftResult.getDraft(),
                    draftResult == null ? null : draftResult.getMissing());
        } catch (Exception e) {
            log.error("对话精灵调用 LLM 失败，userId={}", userId, e);
            return ChatReply.degraded("对话精灵暂时不可用，请稍后再试");
        }
    }

    /** 会话历史（Redis 中的 {role,content}）转 Spring AI Message 列表 */
    private List<Message> toSpringAiMessages(List<ChatSessionMessage> history) {
        List<Message> messages = new ArrayList<>();
        if (history == null) {
            return messages;
        }
        for (ChatSessionMessage m : history) {
            if (m == null || m.getContent() == null) {
                continue;
            }
            switch (m.getRole() == null ? "" : m.getRole()) {
                case "user" -> messages.add(new UserMessage(m.getContent()));
                case "assistant" -> messages.add(new AssistantMessage(m.getContent()));
                case "system" -> messages.add(new SystemMessage(m.getContent()));
                default -> { /* 未知角色跳过 */ }
            }
        }
        return messages;
    }
}
