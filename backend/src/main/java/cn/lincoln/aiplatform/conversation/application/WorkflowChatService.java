package cn.lincoln.aiplatform.conversation.application;

import cn.lincoln.aiplatform.conversation.domain.Conversation;
import cn.lincoln.aiplatform.conversation.domain.ConversationRepository;
import cn.lincoln.aiplatform.conversation.domain.Message;
import cn.lincoln.aiplatform.conversation.domain.MessageRepository;
import cn.lincoln.aiplatform.platform.assistant.AppBindingPort;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.workflow.WorkflowConversationPort;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * 真实对话里的编排应用（0.19.1 C）。
 *
 * <p>★ 与 {@code ChatService} 分开：编排应用没有"模型逐字吐字"这一段，它的输出是 一张图跑完的最终 reply；硬塞进 SSE 装配器会造出一条假的 token
 * 流。这里用普通 JSON 一轮一答，暂停时返回表单，恢复时再走一次。
 *
 * <p>★ 与「试用」共用 {@link WorkflowConversationPort} 背后的执行器/记录器，不在这里 重新解释"暂停算不算失败"。
 */
@Service
public class WorkflowChatService {

  private final ConversationRepository conversations;
  private final MessageRepository messages;
  private final AppBindingPort appBindings;
  private final WorkflowConversationPort workflow;
  private final WorkflowConversationStore executions;

  public WorkflowChatService(
      ConversationRepository conversations,
      MessageRepository messages,
      AppBindingPort appBindings,
      WorkflowConversationPort workflow,
      WorkflowConversationStore executions) {
    this.conversations = conversations;
    this.messages = messages;
    this.appBindings = appBindings;
    this.workflow = workflow;
    this.executions = executions;
  }

  /** 一轮结果。 */
  public record View(
      UUID conversationId,
      UUID userMessageId,
      UUID assistantMessageId,
      String answer,
      boolean paused,
      UUID executionId,
      WorkflowConversationPort.Form form,
      String error,
      String pausedType) {}

  // 不包事务：一次编排可能跑数十秒的模型/工具调用，不能把数据库连接和锁一直攥在手里。
  public View start(UUID userId, UUID appId, UUID conversationId, String question) {
    requireWorkflowApp(appId);
    if (question == null || question.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "问题不能为空", "请输入要交给流程处理的内容");
    }
    Conversation conversation = resolveConversation(userId, appId, conversationId, question);
    Message user = saveUser(conversation, question);
    Message assistant = saveAssistant(conversation);

    Instant began = Instant.now();
    WorkflowConversationPort.Execution execution = workflow.run(appId, conversation.id(), question);
    finish(assistant, execution, began);
    if (execution.paused() && execution.executionId() != null) {
      executions.remember(execution.executionId(), conversation.id(), appId, userId);
    }
    return view(conversation, user, assistant, execution);
  }

  public View resume(
      UUID userId,
      UUID appId,
      UUID conversationId,
      UUID executionId,
      String formValues,
      boolean skip) {
    requireWorkflowApp(appId);
    Conversation conversation = requireConversation(userId, appId, conversationId);
    if (executionId == null || !executions.belongs(executionId, conversationId, appId, userId)) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "这次执行已经不存在了", "刷新对话后重新发起，或回到应用重新开始");
    }
    Message user = saveUser(conversation, "已提交表单");
    Message assistant = saveAssistant(conversation);
    Instant began = Instant.now();
    WorkflowConversationPort.Execution execution =
        workflow.resume(appId, executionId, formValues == null ? "" : formValues, skip);
    finish(assistant, execution, began);
    return view(conversation, user, assistant, execution);
  }

  private void requireWorkflowApp(UUID appId) {
    AppBindingPort.AppBinding app =
        appId == null
            ? null
            : appBindings
                .findVisibleById(appId)
                .orElseThrow(
                    () -> new BusinessException(ErrorCode.NOT_FOUND, "应用不存在或你看不见", "请从应用市场重新进入"));
    if (app == null || !"WORKFLOW".equals(app.assistantType())) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "这不是编排应用", "只有「编排」类型的应用才能走流程对话");
    }
  }

  private Conversation resolveConversation(
      UUID userId, UUID appId, UUID conversationId, String question) {
    if (conversationId != null) {
      return requireConversation(userId, appId, conversationId);
    }
    String title = question.strip().substring(0, Math.min(30, question.strip().length()));
    return conversations.save(new Conversation(UUID.randomUUID(), userId, appId, title));
  }

  private Conversation requireConversation(UUID userId, UUID appId, UUID conversationId) {
    Conversation conversation =
        conversations
            .findById(conversationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "会话不存在", "请刷新页面后重新进入"));
    if (!conversation.userId().equals(userId) || !appId.equals(conversation.assistantId())) {
      // 别人的会话与不存在同一个出口（07 §3.3 纪律 2）。
      throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在", "请刷新页面后重新进入");
    }
    return conversation;
  }

  private Message saveUser(Conversation conversation, String text) {
    Message message = Message.user(UUID.randomUUID(), conversation.id(), text);
    messages.save(message);
    conversations.recordMessage(conversation.id());
    return message;
  }

  private Message saveAssistant(Conversation conversation) {
    Message message = new Message(UUID.randomUUID(), conversation.id(), "");
    messages.save(message);
    conversations.recordMessage(conversation.id());
    return message;
  }

  private void finish(
      Message assistant, WorkflowConversationPort.Execution execution, Instant began) {
    long elapsed = Duration.between(began, Instant.now()).toMillis();
    if (execution.paused()) {
      assistant.appendText("请先填写下面的表单，提交后从这里继续。");
      assistant.complete(null, elapsed);
      messages.save(assistant);
      return;
    }
    if (!execution.ok()) {
      assistant.fail(execution.error() == null ? "流程执行失败" : execution.error(), null, elapsed);
      messages.save(assistant);
      return;
    }
    assistant.appendText(execution.output() == null ? "" : execution.output());
    assistant.complete(null, elapsed);
    messages.save(assistant);
  }

  private static View view(
      Conversation conversation,
      Message user,
      Message assistant,
      WorkflowConversationPort.Execution execution) {
    return new View(
        conversation.id(),
        user.id(),
        assistant.id(),
        execution.output(),
        execution.paused(),
        execution.executionId(),
        execution.form(),
        execution.error(),
        execution.pausedType());
  }
}
