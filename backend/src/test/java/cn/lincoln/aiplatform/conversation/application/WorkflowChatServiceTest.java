package cn.lincoln.aiplatform.conversation.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.lincoln.aiplatform.conversation.domain.Conversation;
import cn.lincoln.aiplatform.conversation.domain.ConversationRepository;
import cn.lincoln.aiplatform.conversation.domain.Message;
import cn.lincoln.aiplatform.conversation.domain.MessageRepository;
import cn.lincoln.aiplatform.platform.assistant.AppBindingPort;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalParams;
import cn.lincoln.aiplatform.platform.workflow.WorkflowConversationPort;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** 0.19.1 C：真实对话里编排应用的暂停 / 归属校验。 */
@ExtendWith(MockitoExtension.class)
class WorkflowChatServiceTest {

  @Mock ConversationRepository conversations;
  @Mock MessageRepository messages;
  @Mock AppBindingPort appBindings;
  @Mock WorkflowConversationPort workflow;
  @Mock WorkflowConversationStore executions;

  private WorkflowChatService service;
  private final UUID userId = UUID.randomUUID();
  private final UUID appId = UUID.randomUUID();
  private final UUID conversationId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    service = new WorkflowChatService(conversations, messages, appBindings, workflow, executions);
    when(appBindings.findVisibleById(appId))
        .thenReturn(
            Optional.of(
                new AppBindingPort.AppBinding(
                    appId,
                    "流程应用",
                    null,
                    List.of(),
                    false,
                    false,
                    "",
                    List.of(),
                    RetrievalParams.platformDefaults(),
                    "WORKFLOW",
                    null)));
  }

  @Test
  void pausedRunReturnsFormAndRemembersExecution() {
    Conversation conversation = new Conversation(conversationId, userId, appId, "问题");
    when(conversations.findById(conversationId)).thenReturn(Optional.of(conversation));
    UUID executionId = UUID.randomUUID();
    WorkflowConversationPort.Form form =
        new WorkflowConversationPort.Form(
            "form-1",
            "需要你补充信息",
            "请填写",
            List.of(
                new WorkflowConversationPort.Form.Field(
                    "name", "姓名", "text", true, null, List.of())));
    when(workflow.run(eq(appId), eq(conversationId), eq("帮我处理")))
        .thenReturn(
            new WorkflowConversationPort.Execution(
                true, null, "请填写表单", true, executionId, form, "FORM_NODE"));

    WorkflowChatService.View view = service.start(userId, appId, conversationId, "帮我处理");

    assertThat(view.paused()).isTrue();
    assertThat(view.form()).isEqualTo(form);
    assertThat(view.executionId()).isEqualTo(executionId);
    verify(executions).remember(executionId, conversationId, appId, userId);
    verify(messages, org.mockito.Mockito.times(3)).save(any(Message.class));
  }

  @Test
  void resumeRejectsExecutionFromAnotherConversation() {
    Conversation conversation = new Conversation(conversationId, userId, appId, "问题");
    when(conversations.findById(conversationId)).thenReturn(Optional.of(conversation));
    when(executions.belongs(any(), eq(conversationId), eq(appId), eq(userId))).thenReturn(false);

    assertThatThrownBy(
            () ->
                service.resume(
                    userId, appId, conversationId, UUID.randomUUID(), "{\"name\":\"张三\"}", false))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("执行");

    verify(workflow, never()).resume(any(), any(), any(), anyBoolean());
  }
}
