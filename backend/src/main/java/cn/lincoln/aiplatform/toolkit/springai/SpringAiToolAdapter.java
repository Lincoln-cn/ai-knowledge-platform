package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.Artifact;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import tools.jackson.databind.ObjectMapper;

/**
 * 把 Spring AI 的 {@code @Tool} 方法适配成平台自己的 {@link ToolExecutor}。
 *
 * <p>★ 为什么每次调用都重建工具对象：{@code ToolRegistry.resolve(name, scope)} 没有会话参数， 而有状态工具（工作区、待办清单）
 * 必须按会话隔离。适配器因此只记住"怎么造工具"，不记住工具实例 —— 状态一律从 {@link InvocationRequest} 取。
 *
 * <p>★ 为什么用 {@link ToolContext} 旁路产物：Spring AI 的 {@code ToolCallback.call} 只返回字符串， 而平台的结果要带 {@link
 * Artifact}。这里放一个可变列表进上下文，工具内部若拿到它就可以追加产物； 社区工具不需要， 迁移 Python 这类有产物的工具时再用。
 */
public final class SpringAiToolAdapter {

  private static final Logger log = LoggerFactory.getLogger(SpringAiToolAdapter.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private SpringAiToolAdapter() {}

  /** 一个工具对象上声明的全部 {@code @Tool} 方法，各生成一个执行器。 */
  public static List<ToolExecutor> adaptAll(Supplier<Object> toolFactory) {
    Object probe = toolFactory.get();
    ToolCallback[] callbacks =
        MethodToolCallbackProvider.builder().toolObjects(probe).build().getToolCallbacks();
    List<ToolExecutor> executors = new ArrayList<>(callbacks.length);
    for (ToolCallback callback : callbacks) {
      executors.add(new CallbackExecutor(toolFactory, callback.getToolDefinition()));
    }
    return List.copyOf(executors);
  }

  /** 适配单个工具名（同一个对象上可能有多个 {@code @Tool}）。 */
  public static ToolExecutor adapt(Supplier<Object> toolFactory, String name) {
    return adaptAll(toolFactory).stream()
        .filter(executor -> executor.name().equals(name))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("工具对象上没有 @Tool 方法：" + name));
  }

  private static final class CallbackExecutor implements ToolExecutor {

    private final Supplier<Object> toolFactory;
    private final ToolCallback fixedCallback;
    private final org.springframework.ai.tool.definition.ToolDefinition definition;
    private final ToolSpec spec;
    private final Map<String, Running> running = new ConcurrentHashMap<>();

    private CallbackExecutor(
        Supplier<Object> toolFactory,
        org.springframework.ai.tool.definition.ToolDefinition definition) {
      this.toolFactory = toolFactory;
      this.fixedCallback = null;
      this.definition = definition;
      this.spec = toSpec(definition);
    }

    private CallbackExecutor(ToolCallback fixedCallback) {
      this.toolFactory = null;
      this.fixedCallback = fixedCallback;
      this.definition = fixedCallback.getToolDefinition();
      this.spec = toSpec(definition);
    }

    @Override
    public String name() {
      return spec.name();
    }

    @Override
    public ToolSpec spec() {
      return spec;
    }

    @Override
    public InvocationResult invoke(InvocationRequest request) {
      long started = System.nanoTime();
      ArtifactSink artifacts = new ArtifactSink();
      InvocationScope.set(request);
      Running runningCall = new Running(Thread.currentThread(), new Cancellation());
      running.put(request.invocationId(), runningCall);
      try {
        ToolCallback callback = callbackFor(definition.name());
        String json = MAPPER.writeValueAsString(request.arguments());
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("aip.invocation", request);
        context.put("aip.artifacts", artifacts);
        context.put("aip.cancel", runningCall.cancellation());
        String text = callback.call(json, new ToolContext(context));
        return InvocationResult.succeeded(plainText(text), artifacts.snapshot(), elapsed(started));
      } catch (ToolExecutionException e) {
        if (interrupted(e)) {
          Thread.interrupted();
          return InvocationResult.failed(
              InvocationResult.Status.CANCELLED, "等待被中断", "TOOL_CANCELLED", elapsed(started));
        }
        log.debug("社区工具执行失败：{} - {}", name(), e.getMessage());
        return InvocationResult.failed(
            InvocationResult.Status.FAILED,
            "工具执行失败：" + rootMessage(e),
            "TOOL_FAILED",
            elapsed(started));
      } catch (Exception e) {
        if (interrupted(e)) {
          Thread.interrupted();
          return InvocationResult.failed(
              InvocationResult.Status.CANCELLED, "等待被中断", "TOOL_CANCELLED", elapsed(started));
        }
        log.debug("社区工具调用异常：{} - {}", name(), e.getMessage());
        return InvocationResult.failed(
            InvocationResult.Status.FAILED,
            "工具执行失败：" + rootMessage(e),
            "TOOL_FAILED",
            elapsed(started));
      } finally {
        running.remove(request.invocationId());
        InvocationScope.clear();
      }
    }

    @Override
    public void cancel(String invocationId) {
      Running call = running.get(invocationId);
      if (call == null) {
        return;
      }
      call.thread().interrupt();
      call.cancellation().run();
    }

    private static boolean interrupted(Throwable error) {
      Throwable cursor = error;
      while (cursor != null) {
        if (cursor instanceof InterruptedException) {
          return true;
        }
        cursor = cursor.getCause() == cursor ? null : cursor.getCause();
      }
      return false;
    }

    /**
     * Spring AI 会把 {@code String} 返回值再 JSON 序列化一次（{@code "hello"}）。平台的事件与 ToolLoop
     * 一直按“纯文本”消费，所以这里只剥最外层的字符串引号，不动对象/数组。
     */
    private static String plainText(String text) {
      if (text == null) {
        return "";
      }
      if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
        try {
          return MAPPER.readValue(text, String.class);
        } catch (Exception ignored) {
          return text;
        }
      }
      return text;
    }

    private ToolCallback callbackFor(String toolName) {
      if (fixedCallback != null) {
        return fixedCallback;
      }
      ToolCallback[] callbacks =
          MethodToolCallbackProvider.builder()
              .toolObjects(toolFactory.get())
              .build()
              .getToolCallbacks();
      for (ToolCallback callback : callbacks) {
        if (callback.getToolDefinition().name().equals(toolName)) {
          return callback;
        }
      }
      throw new IllegalStateException("工具对象上找不到 @Tool 方法：" + toolName);
    }
  }

  /** 适配已经构建好的 {@link ToolCallback}（例如 SkillsTool 这类以 builder 产出的工具）。 */
  public static List<ToolExecutor> adaptCallbacks(List<ToolCallback> callbacks) {
    if (callbacks == null || callbacks.isEmpty()) {
      return List.of();
    }
    return callbacks.stream().map(CallbackExecutor::new).map(ToolExecutor.class::cast).toList();
  }

  @SuppressWarnings("unchecked")
  private static ToolSpec toSpec(org.springframework.ai.tool.definition.ToolDefinition definition) {
    Map<String, Object> parameters = new LinkedHashMap<>();
    try {
      Object parsed = MAPPER.readValue(definition.inputSchema(), Map.class);
      if (parsed instanceof Map<?, ?> map) {
        parameters.putAll((Map<String, Object>) map);
      }
    } catch (Exception e) {
      log.warn("工具 {} 的 inputSchema 解析失败，按空参数处理：{}", definition.name(), e.getMessage());
      parameters.put("type", "object");
      parameters.put("properties", Map.of());
    }
    return new ToolSpec(definition.name(), definition.description(), parameters);
  }

  private static long elapsed(long startedNanos) {
    return (System.nanoTime() - startedNanos) / 1_000_000L;
  }

  private static String rootMessage(Throwable error) {
    Throwable cursor = error;
    while (cursor.getCause() != null && cursor.getCause() != cursor) {
      cursor = cursor.getCause();
    }
    String message = cursor.getMessage();
    return message == null || message.isBlank() ? cursor.getClass().getSimpleName() : message;
  }

  /** 工具可注册“取消时先做这件事”（例如杀掉子进程），再让线程中断兜底。 */
  public static final class Cancellation {
    private final AtomicReference<Runnable> hook = new AtomicReference<>();

    public void register(Runnable action) {
      hook.set(action);
    }

    void run() {
      Runnable action = hook.get();
      if (action != null) {
        action.run();
      }
    }
  }

  private record Running(Thread thread, Cancellation cancellation) {}

  /** 工具内部可以往这里追加产物；适配器在调用结束后取走。 */
  public static final class ArtifactSink {
    private final List<Artifact> artifacts = new ArrayList<>();

    public void add(Artifact artifact) {
      if (artifact != null) {
        artifacts.add(artifact);
      }
    }

    List<Artifact> snapshot() {
      return List.copyOf(artifacts);
    }
  }
}
