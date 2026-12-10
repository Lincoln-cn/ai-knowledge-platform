package cn.lincoln.aiplatform.assistant.application;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.lincoln.aiplatform.platform.model.ChatPort;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** AI 对话节点：画布提示词、角色设定与 `form_data` 变量真的进到发给模型的那段文本里。 */
class AiChatNodeExecutorPromptTest {

  private static final UUID MODEL = UUID.randomUUID();

  @Test
  void formFieldAndRolePromptReachTheModel() {
    AtomicReference<String> sent = new AtomicReference<>();
    AiChatNodeExecutor executor = new AiChatNodeExecutor(capture(sent));
    FlowState state = new FlowState();
    state.write("form_data_scenario", "差旅报销", KeyUpdate.REPLACE);
    state.write("form_data_question", "住宿标准是多少？", KeyUpdate.REPLACE);

    WorkflowNodeContext context =
        new WorkflowNodeContext(
            UUID.randomUUID(),
            "ai-1",
            "AI_CHAT_NODE",
            "差旅报销 住宿标准是多少？",
            state,
            Map.of(
                "modelId",
                MODEL.toString(),
                "rolePrompt",
                "你是企业制度问答助手，只依据资料回答。",
                "prompt",
                "场景：${form_data.scenario}\n问题：${form_data.question}"));

    executor.execute(context);

    String prompt = sent.get();
    assertTrue(prompt.contains("角色设定：\n你是企业制度问答助手"), "角色设定要在最前面");
    assertTrue(prompt.contains("场景：差旅报销"), "form_data 的平铺键要解析");
    assertTrue(prompt.contains("问题：住宿标准是多少？"), "第二个字段也要解析");
  }

  @Test
  void legacyDefaultTemplateFallsBackToBuiltInPrompt() {
    AtomicReference<String> sent = new AtomicReference<>();
    AiChatNodeExecutor executor = new AiChatNodeExecutor(capture(sent));
    FlowState state = new FlowState();
    state.write(SearchDatasetNodeExecutor.RESULT_KEY, "住宿标准：一线城市 600 元。", KeyUpdate.REPLACE);

    WorkflowNodeContext context =
        new WorkflowNodeContext(
            UUID.randomUUID(),
            "ai-1",
            "AI_CHAT_NODE",
            "住宿标准是多少？",
            state,
            Map.of(
                "modelId", MODEL.toString(), "prompt", AiChatNodeExecutor.LEGACY_DEFAULT_PROMPT));

    executor.execute(context);

    assertTrue(sent.get().contains("住宿标准：一线城市 600 元。"), "旧默认模板要继续走带资料的内置提示词");
    assertTrue(sent.get().contains("问题：住宿标准是多少？"), "用户问题不能丢");
    assertTrue(!sent.get().contains("{{"), "旧花括号模板不能被原样发给模型");
  }

  @Test
  void unresolvedVariableFailsLoudly() {
    AiChatNodeExecutor executor = new AiChatNodeExecutor(capture(new AtomicReference<>()));
    WorkflowNodeContext context =
        new WorkflowNodeContext(
            UUID.randomUUID(),
            "ai-1",
            "AI_CHAT_NODE",
            "问题",
            new FlowState(),
            Map.of("modelId", MODEL.toString(), "prompt", "场景：${form_data.missing}"));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> executor.execute(context));
    assertTrue(error.getMessage().contains("${form_data.missing}"), "报错要指出是哪个变量没解析到");
  }

  private static ChatPort capture(AtomicReference<String> sent) {
    return new ChatPort() {
      @Override
      public Optional<UUID> pickChatModel() {
        return Optional.of(MODEL);
      }

      @Override
      public String complete(UUID modelId, String prompt, Duration timeout) {
        sent.set(prompt);
        return "回答";
      }

      @Override
      public <T> T completeAs(UUID modelId, String prompt, Class<T> type, Duration timeout) {
        return null;
      }
    };
  }
}
