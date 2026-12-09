package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 当前这一轮工具循环实际使用的模型目录 id。
 *
 * <p>★ 为什么单独放一个线程上下文，而不是塞进 {@link InvocationRequest}：子代理类工具（{@code Task}）是在 {@code
 * ToolExecutor.invoke} 里再发起一次模型请求的，它拿不到对话链路的局部变量；而 {@code InvocationRequest}
 * 是"一次工具调用"的快照，模型选择属于"一轮对话"的上下文，粒度不同。
 *
 * <p>★ 为什么不放在 {@code toolkit.springai}：{@code ToolLoop}（toolkit 核心）与 {@code ChatService}
 * （conversation）都要读写它，放在 springai 会让核心反过来依赖适配层。放在 toolkit 根包，两边都能用。
 *
 * <p>调用方必须在进入工具循环前设置、离开时清理；不设置时子代理回退到部署默认模型。
 */
public final class ToolCallContext {

  private static final ThreadLocal<UUID> MODEL_ID = new ThreadLocal<>();

  private ToolCallContext() {}

  private static final ThreadLocal<Run> RUN = new ThreadLocal<>();

  public static void setModelId(UUID modelId) {
    MODEL_ID.set(modelId);
  }

  public static UUID modelId() {
    return MODEL_ID.get();
  }

  /** 这一轮工具循环的完整上下文；Task 子代理用它跑自己的多轮工具循环。 */
  public static void setRun(Run run) {
    RUN.set(run);
  }

  public static Run run() {
    return RUN.get();
  }

  public static void clear() {
    MODEL_ID.remove();
    RUN.remove();
  }

  /**
   * 一轮工具循环的快照。
   *
   * @param registry 当前注册表（子代理据此执行工具）
   * @param chat 当前模型端口
   * @param tools 本轮可用的工具（子代理会去掉 Task，避免递归）
   */
  public record Run(
      ToolRegistry registry,
      ChatPort chat,
      List<ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      Duration timeout) {

    public Run {
      tools = tools == null ? List.of() : List.copyOf(tools);
      kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
    }
  }
}
