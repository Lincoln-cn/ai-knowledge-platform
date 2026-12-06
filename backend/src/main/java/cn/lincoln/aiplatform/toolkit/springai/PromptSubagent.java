package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.toolkit.ToolCallContext;
import java.util.Map;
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
 * <p>它没有工具，只做阅读上下文后的归纳与拆解；需要动手的子任务仍应回到主代理。这样接的是“真执行”，不是把 Task 工具 注册成空壳——主代理确实会拿到一段由另一个模型请求产生的结果。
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
      return "只做阅读与归纳的分析员，不调用工具；适合让另一个上下文独立拆解问题或总结材料。";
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

    @Override
    public String getKind() {
      return KIND;
    }

    @Override
    public String execute(TaskCall call, SubagentDefinition definition) {
      String system =
          "你是「" + definition.getName() + "」。" + definition.getDescription() + " 只输出结论与依据，不要假装调用工具。";
      String prompt = call.prompt() == null ? "" : call.prompt();
      // ★ 优先用这一轮对话实际选中的模型；没有模型上下文时才回退到全局 ChatClient。
      java.util.UUID modelId = ToolCallContext.modelId();
      String text;
      if (subagentChat != null && modelId != null) {
        text = subagentChat.complete(modelId, system, prompt);
      } else {
        text = chatClientBuilder.build().prompt().system(system).user(prompt).call().content();
      }
      return text == null || text.isBlank() ? "（子代理没有返回内容）" : text;
    }
  }
}
