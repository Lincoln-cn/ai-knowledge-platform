package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.toolkit.ToolCallContext;
import cn.lincoln.aiplatform.toolkit.ToolLoop;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springaicommunity.agent.common.task.subagent.SubagentDefinition;
import org.springaicommunity.agent.common.task.subagent.SubagentExecutor;
import org.springaicommunity.agent.common.task.subagent.SubagentReference;
import org.springaicommunity.agent.common.task.subagent.SubagentResolver;
import org.springaicommunity.agent.common.task.subagent.SubagentType;
import org.springaicommunity.agent.common.task.subagent.TaskCall;
import org.springframework.ai.chat.client.ChatClient;

/**
 * 通用子代理：把 Task 工具的一次调用变成一次独立的模型请求。
 *
 * <p>0.18.0 起它带着当前应用的工具有限多轮（最多 3 轮 / 单轮 5 次），但仍过滤 Task（防递归）与
 * AskUserQuestion（子代理不弹用户问题）；没有运行上下文时才退回一次性补全。这样接的是“真执行”，不是把 Task 工具注册成空壳——主代理确实会拿到一段由另一个模型请求产生的结果。
 */
public final class PromptSubagent {

  public static final String KIND = "general";
  private static final String URI = "classpath:subagents/general.md";

  private PromptSubagent() {}

  public static SubagentType type(
      SubagentChatPort subagentChat, ChatClient.Builder chatClientBuilder) {
    SubagentDefinition definition = new Definition();
    return new SubagentType(
        new Resolver(definition), new Executor(subagentChat, chatClientBuilder));
  }

  /**
   * Task 工具的“可选子代理清单”来自 {@code subagentReferences}，不是 {@code subagentTypes}。
   *
   * <p>{@code subagentTypes} 只负责“拿到 reference 之后怎么执行”，如果清单为空，模型给什么名字都会报 “No subagent
   * found”。这里把本类的定义引用暴露出去，装配时两处都要传。
   */
  public static SubagentReference reference() {
    return new Definition().getReference();
  }

  private record Definition() implements SubagentDefinition {

    @Override
    public String getName() {
      return "通用分析员";
    }

    @Override
    public String getDescription() {
      return "在独立上下文里阅读、归纳，必要时调用工具；不弹用户问题，适合拆解问题或总结材料。";
    }

    @Override
    public String getKind() {
      return KIND;
    }

    @Override
    public SubagentReference getReference() {
      return new SubagentReference(URI, KIND, Map.of());
    }
  }

  private record Resolver(SubagentDefinition definition) implements SubagentResolver {

    @Override
    public boolean canResolve(SubagentReference reference) {
      return reference != null && KIND.equals(reference.kind());
    }

    @Override
    public SubagentDefinition resolve(SubagentReference reference) {
      return definition;
    }
  }

  private record Executor(SubagentChatPort subagentChat, ChatClient.Builder chatClientBuilder)
      implements SubagentExecutor {

    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(PromptSubagent.class);

    /** 0.18.0：子任务检查点只保留“上一次最终回答”，恢复时作为上下文继续；不重放已执行的工具。 */
    private static final Map<String, String> CHECKPOINTS = new ConcurrentHashMap<>();

    private static final int MAX_CHECKPOINTS = 200;

    @Override
    public String getKind() {
      return KIND;
    }

    @Override
    public String execute(TaskCall call, SubagentDefinition definition) {
      String system =
          "你是「"
              + definition.getName()
              + "」。"
              + definition.getDescription()
              + " 只输出结论与依据；可以用工具，但不要把工具调用过程写进最终结论。";
      String prompt = call.prompt() == null ? "" : call.prompt();
      String checkpointId =
          call.resume() == null || call.resume().isBlank()
              ? UUID.randomUUID().toString().substring(0, 8)
              : call.resume();
      String checkpoint = CHECKPOINTS.get(checkpointId);
      if (checkpoint != null) {
        prompt = "上一次子任务的结果：\n" + checkpoint + "\n\n继续：" + prompt;
      }
      // ★ 优先用这一轮对话实际选中的模型；没有模型上下文时才回退到全局 ChatClient。
      java.util.UUID modelId = ToolCallContext.modelId();
      ToolCallContext.Run run = ToolCallContext.run();
      String text;
      if (run != null && modelId != null && !run.tools().isEmpty() && run.chat() != null) {
        // ★ 0.18.0：子代理不再是“一次性补全”，而是带着当前应用的工具有限多轮。
        //   去掉 Task（递归）与 AskUserQuestion（子代理不该弹用户问题），其余工具仍然受同一 ScopeFilter 约束。
        List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> tools =
            run.tools().stream()
                .filter(tool -> !"Task".equals(tool.name()))
                .filter(tool -> !"AskUserQuestionTool".equals(tool.name()))
                .toList();
        if (!tools.isEmpty()) {
          ToolLoop loop = new ToolLoop(run.chat(), run.registry(), 3, 5);
          List<ChatMessage> conversation = List.of(ChatMessage.user(system + "\n\n" + prompt));
          ToolLoop.Result result;
          try {
            result =
                loop.run(
                    modelId,
                    conversation,
                    tools,
                    run.scope(),
                    run.subjectId(),
                    run.clearance(),
                    run.conversationId(),
                    run.kbIds(),
                    run.timeout(),
                    ToolLoop.Listener.noop());
          } catch (RuntimeException first) {
            // ★ 只重试一次：模型/上游的瞬时失败值得再给一次；工具是否幂等由工具自己负责。
            log.warn("子代理首轮失败，重试一次：{}", first.getMessage());
            result =
                loop.run(
                    modelId,
                    conversation,
                    tools,
                    run.scope(),
                    run.subjectId(),
                    run.clearance(),
                    run.conversationId(),
                    run.kbIds(),
                    run.timeout(),
                    ToolLoop.Listener.noop());
          }
          text = result.text();
        } else {
          text = oneShot(subagentChat, chatClientBuilder, modelId, system, prompt);
        }
      } else {
        text = oneShot(subagentChat, chatClientBuilder, modelId, system, prompt);
      }
      if (text == null || text.isBlank()) {
        return "（子代理没有返回内容）";
      }
      remember(checkpointId, text);
      return text + "\n\n（续跑标识：" + checkpointId + "）";
    }

    private static void remember(String id, String text) {
      if (CHECKPOINTS.size() >= MAX_CHECKPOINTS) {
        CHECKPOINTS.clear();
      }
      CHECKPOINTS.put(id, text);
    }

    private static String oneShot(
        SubagentChatPort subagentChat,
        ChatClient.Builder chatClientBuilder,
        java.util.UUID modelId,
        String system,
        String prompt) {
      if (subagentChat != null && modelId != null) {
        return subagentChat.complete(modelId, system, prompt);
      }
      return chatClientBuilder.build().prompt().system(system).user(prompt).call().content();
    }
  }
}
