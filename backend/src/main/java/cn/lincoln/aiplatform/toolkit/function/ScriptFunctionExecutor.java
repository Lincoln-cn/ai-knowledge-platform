package cn.lincoln.aiplatform.toolkit.function;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * 函数库里的一条用户脚本，包装成 {@link ToolExecutor}（{@code 0.19.0} · C3）。
 *
 * <p>★ 这个执行器<strong>不挂载任何目录</strong>：用户脚本拿不到会话工作区，也拿不到宿主机路径。 它只接收一段 JSON（stdin），只返回 stdout；要文件就该走
 * {@code python} 工具，而不是函数库。
 *
 * <p>★ 资源边界：{@code --network none}、{@code --read-only}、{@code --tmpfs /tmp}、内存/CPU/PID 限额、 非
 * root；超时由 {@link FunctionDefinition#timeoutMs()} 决定（上限 30 秒，服务层已校验）。
 *
 * <p>★ 失败不抛异常，统一返回五态：容器起不来是 {@code LAUNCH_FAILED}，超时是 {@code TIMEOUT}， 脚本退出码非 0 是 {@code
 * FAILED}，用户停止是 {@code CANCELLED}。审计由 {@code ToolInvocationPort} 统一写。
 */
public class ScriptFunctionExecutor implements ToolExecutor {

  private static final Logger log = LoggerFactory.getLogger(ScriptFunctionExecutor.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int MAX_TEXT = 8_000;

  private final FunctionDefinition definition;
  private final String image;
  private final Map<String, Process> running = new ConcurrentHashMap<>();
  private final Map<String, String> containers = new ConcurrentHashMap<>();
  private final Set<String> cancelled = ConcurrentHashMap.newKeySet();

  public ScriptFunctionExecutor(FunctionDefinition definition, String image) {
    this.definition = definition;
    this.image = image;
  }

  @Override
  public String name() {
    return definition.toolName();
  }

  @Override
  public ToolSpec spec() {
    return new ToolSpec(definition.toolName(), definition.description(), definition.parameters());
  }

  @Override
  public InvocationResult invoke(InvocationRequest request) {
    long startedAt = System.currentTimeMillis();
    String container = containerName(request.invocationId());
    try {
      List<String> command = command(definition, image, container);
      Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
      running.put(request.invocationId(), process);
      containers.put(request.invocationId(), container);

      // 边跑边读 stdout：输出超过管道缓冲区时只 waitFor 不读会把进程卡死。
      CompletableFuture<String> output =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return readLimited(process.getInputStream());
                } catch (IOException exception) {
                  return "";
                }
              });

      try (OutputStream stdin = process.getOutputStream()) {
        stdin.write(JSON.writeValueAsBytes(request.arguments()));
      }

      boolean finished = process.waitFor(definition.timeoutMs(), TimeUnit.MILLISECONDS);
      long elapsed = System.currentTimeMillis() - startedAt;
      boolean wasCancelled = cancelled.remove(request.invocationId());
      if (!finished) {
        process.destroyForcibly();
        removeContainer(container);
        return InvocationResult.failed(
            InvocationResult.Status.TIMEOUT,
            "函数执行超时（" + definition.timeoutMs() + " ms），已终止",
            "TOOL_TIMEOUT",
            elapsed);
      }

      String text;
      try {
        text = output.get(2, TimeUnit.SECONDS);
      } catch (TimeoutException | ExecutionException exception) {
        text = "";
      }
      int exit = process.exitValue();
      if (wasCancelled) {
        return InvocationResult.failed(
            InvocationResult.Status.CANCELLED,
            "已停止。" + (text.isBlank() ? "" : text),
            "TOOL_CANCELLED",
            elapsed);
      }
      if (exit == 0) {
        return InvocationResult.succeeded(text.isBlank() ? "（没有输出）" : text, elapsed);
      }
      return InvocationResult.failed(
          InvocationResult.Status.FAILED,
          "退出码 " + exit + "。" + (text.isBlank() ? "（没有输出）" : text),
          "TOOL_EXIT_" + exit,
          elapsed);
    } catch (IOException | InterruptedException exception) {
      long elapsed = System.currentTimeMillis() - startedAt;
      if (exception instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.warn("函数 {} 执行失败：{}", definition.name(), exception.getMessage());
      return InvocationResult.failed(
          InvocationResult.Status.LAUNCH_FAILED,
          "执行环境没起来（Docker 是否可用？）：" + exception.getMessage(),
          "CONTAINER_LAUNCH_FAILED",
          elapsed);
    } finally {
      running.remove(request.invocationId());
      containers.remove(request.invocationId());
    }
  }

  @Override
  public void cancel(String invocationId) {
    cancelled.add(invocationId);
    Process process = running.remove(invocationId);
    if (process != null) {
      process.destroyForcibly();
    }
    String container = containers.remove(invocationId);
    if (container != null) {
      removeContainer(container);
    }
  }

  /** 包级可见，测试用它钉住“没有网络/没有挂载/非 root”。 */
  static List<String> command(FunctionDefinition definition, String image, String container) {
    List<String> command = new ArrayList<>();
    command.add("docker");
    command.add("run");
    command.add("--rm");
    command.add("--name");
    command.add(container);
    command.add("--network");
    command.add("none");
    command.add("--read-only");
    command.add("--tmpfs");
    command.add("/tmp:rw,noexec,nosuid,size=16m");
    command.add("--memory");
    command.add("128m");
    command.add("--cpus");
    command.add("0.5");
    command.add("--pids-limit");
    command.add("32");
    command.add("--user");
    command.add("65534:65534");
    command.add("--cap-drop");
    command.add("ALL");
    command.add("--security-opt");
    command.add("no-new-privileges");
    command.add("-i");
    command.add("-e");
    command.add("PYTHONDONTWRITEBYTECODE=1");
    command.add(image);
    command.add("python");
    command.add("-c");
    command.add(definition.code());
    return command;
  }

  private static String containerName(String invocationId) {
    String safe = invocationId == null ? "call" : invocationId.replaceAll("[^a-zA-Z0-9_.-]", "");
    if (safe.isBlank()) {
      safe = "call";
    }
    return "aip-fn-" + (safe.length() > 40 ? safe.substring(0, 40) : safe);
  }

  private static void removeContainer(String container) {
    try {
      new ProcessBuilder("docker", "rm", "-f", container)
          .redirectErrorStream(true)
          .start()
          .waitFor(5, TimeUnit.SECONDS);
    } catch (IOException | InterruptedException exception) {
      if (exception instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.warn("清理函数容器 {} 失败：{}", container, exception.getMessage());
    }
  }

  private static String readLimited(InputStream stream) throws IOException {
    byte[] buffer = new byte[4096];
    var text = new StringBuilder();
    boolean truncated = false;
    int read;
    // 即使已经截断也要继续把管道读空：否则子进程写满缓冲区后会卡死，waitFor 只能等到超时。
    while ((read = stream.read(buffer)) >= 0) {
      if (truncated) {
        continue;
      }
      text.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
      if (text.length() > MAX_TEXT) {
        text.setLength(MAX_TEXT);
        truncated = true;
      }
    }
    return truncated ? text + "\n…（输出已截断）" : text.toString();
  }
}
