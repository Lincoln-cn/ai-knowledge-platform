package cn.lincoln.aiplatform.toolkit.springai;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.platform.model.ToolCall;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolCallContext;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.ToolRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.agent.common.task.subagent.SubagentDefinition;
import org.springaicommunity.agent.common.task.subagent.SubagentType;
import org.springaicommunity.agent.common.task.subagent.TaskCall;

/** 子代理必须用“这一轮应用选的模型”，而不是部署级默认模型。 */
class PromptSubagentTest {

  @AfterEach
  void clear() {
    ToolCallContext.clear();
  }

  @Test
  void usesTheModelOfTheCurrentTurn() {
    UUID modelId = UUID.randomUUID();
    AtomicReference<UUID> seen = new AtomicReference<>();
    SubagentChatPort port =
        (id, system, user) -> {
          seen.set(id);
          return "子代理回答：" + user;
        };

    SubagentType type = PromptSubagent.type(port, null);
    SubagentDefinition definition = type.resolver().resolve(PromptSubagent.reference());
    ToolCallContext.setModelId(modelId);

    String text =
        type.executor()
            .execute(new TaskCall("看看这段", "把这段材料归纳成三点", "general", null, null, false), definition);

    assertThat(seen.get()).isEqualTo(modelId);
    assertThat(text).startsWith("子代理回答：把这段材料归纳成三点");
    assertThat(text).contains("续跑标识：");
  }

  @Test
  void runsToolsForMultipleRoundsAndFiltersRecursiveTools() {
    UUID modelId = UUID.randomUUID();
    UUID subject = UUID.randomUUID();
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<List<String>> declared = new AtomicReference<>();
    AtomicReference<List<ChatMessage>> secondRound = new AtomicReference<>();

    ChatPort chat =
        new ChatPort() {
          @Override
          public Optional<UUID> pickChatModel() {
            return Optional.of(modelId);
          }

          @Override
          public String complete(UUID id, String prompt, Duration timeout) {
            throw new AssertionError("多轮分支不应走三参 complete");
          }

          @Override
          public <T> T completeAs(UUID id, String prompt, Class<T> type, Duration timeout) {
            throw new AssertionError("多轮分支不应走结构化输出");
          }

          @Override
          public LoopReply complete(
              UUID id, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout) {
            declared.set(tools.stream().map(ToolSpec::name).toList());
            if (calls.getAndIncrement() == 0) {
              return new LoopReply(
                  "", List.of(new ToolCall("call-1", "echo", "{}")), "tool_calls", null);
            }
            secondRound.set(List.copyOf(messages));
            return LoopReply.text("子代理最终回答", null);
          }
        };

    ToolSpec echo = new ToolSpec("echo", "回声", Map.of());
    ToolExecutor executor =
        new ToolExecutor() {
          @Override
          public String name() {
            return "echo";
          }

          @Override
          public ToolSpec spec() {
            return echo;
          }

          @Override
          public InvocationResult invoke(InvocationRequest request) {
            return InvocationResult.succeeded("工具已执行", 1);
          }

          @Override
          public void cancel(String invocationId) {}
        };
    ToolRegistry registry =
        new ToolRegistry() {
          @Override
          public List<ToolSpec> visibleTools(UUID id, ScopeFilter scope) {
            return List.of(echo, new ToolSpec("Task", "递归", Map.of()));
          }

          @Override
          public ToolExecutor resolve(String name, ScopeFilter scope) {
            return "echo".equals(name) ? executor : null;
          }
        };

    ToolCallContext.setModelId(modelId);
    ToolCallContext.setRun(
        new ToolCallContext.Run(
            registry,
            chat,
            List.of(
                echo,
                new ToolSpec("Task", "递归", Map.of()),
                new ToolSpec("AskUserQuestionTool", "问用户", Map.of())),
            ScopeFilter.unrestricted(subject, Set.of()),
            subject,
            ClassificationLevel.PUBLIC,
            UUID.randomUUID(),
            List.of(),
            Duration.ofSeconds(30)));

    SubagentType type = PromptSubagent.type((id, system, user) -> "不应走一次性补全", null);
    SubagentDefinition definition = type.resolver().resolve(PromptSubagent.reference());
    String text =
        type.executor()
            .execute(new TaskCall("分析", "用工具查一下", "general", null, null, false), definition);

    assertThat(calls.get()).isEqualTo(2);
    assertThat(declared.get()).containsExactly("echo");
    assertThat(secondRound.get()).isNotNull();
    assertThat(secondRound.get().stream().map(ChatMessage::role)).contains(ChatMessage.Role.TOOL);
    assertThat(text).startsWith("子代理最终回答");
    assertThat(text).contains("续跑标识：");
  }

  @Test
  void resumesFromCheckpointAndReusesThePriorResult() {
    UUID modelId = UUID.randomUUID();
    UUID subject = UUID.randomUUID();
    AtomicReference<String> secondPrompt = new AtomicReference<>();
    AtomicInteger calls = new AtomicInteger();
    ChatPort chat =
        new ChatPort() {
          @Override
          public Optional<UUID> pickChatModel() {
            return Optional.of(modelId);
          }

          @Override
          public String complete(UUID id, String prompt, Duration timeout) {
            return "一次性";
          }

          @Override
          public <T> T completeAs(UUID id, String prompt, Class<T> type, Duration timeout) {
            throw new UnsupportedOperationException();
          }

          @Override
          public LoopReply complete(
              UUID id, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout) {
            if (calls.getAndIncrement() == 1) {
              secondPrompt.set(messages.get(0).content());
            }
            return LoopReply.text("第二次回答", null);
          }
        };
    ToolRegistry registry =
        new ToolRegistry() {
          @Override
          public List<ToolSpec> visibleTools(UUID id, ScopeFilter scope) {
            return List.of(new ToolSpec("echo", "回声", Map.of()));
          }

          @Override
          public ToolExecutor resolve(String name, ScopeFilter scope) {
            return null;
          }
        };
    ToolCallContext.setModelId(modelId);
    ToolCallContext.setRun(
        new ToolCallContext.Run(
            registry,
            chat,
            List.of(new ToolSpec("echo", "回声", Map.of())),
            ScopeFilter.unrestricted(subject, Set.of()),
            subject,
            ClassificationLevel.PUBLIC,
            UUID.randomUUID(),
            List.of(),
            Duration.ofSeconds(30)));

    SubagentType type = PromptSubagent.type((id, system, user) -> "一次性", null);
    SubagentDefinition definition = type.resolver().resolve(PromptSubagent.reference());
    String first =
        type.executor()
            .execute(new TaskCall("第一次", "先做一半", "general", null, null, false), definition);
    String resumeId = first.substring(first.indexOf("续跑标识：") + 5).replace("）", "").trim();
    String second =
        type.executor()
            .execute(new TaskCall("继续", "接着做", "general", null, resumeId, false), definition);

    assertThat(secondPrompt.get()).contains("上一次子任务的结果").contains("第二次回答");
    assertThat(second).startsWith("第二次回答");
  }
}
