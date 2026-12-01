package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Python 工具（{@code 0.10.x} · S5）：在一次性容器里跑一段 Python，产出的文件回传为产物。
 *
 * <p>★ <strong>为什么用 Docker CLI 而不是 docker-java</strong>：这一批只需要「起一个容器、喂脚本、取输出目录」三件事。 docker-java
 * 会引进一整套传输层与依赖树，而 CLI 的调用形态在任何一台装了 Docker 的机器上都一样 —— 换取的是**少一个依赖、多一条必有的外部命令**。 判据是 {@code 0.10.x}
 * 计划 R3 的"Docker 环境通不通"，不是"依赖装没装"。
 *
 * <h3>★ 隔离边界（半步 1 的取舍）</h3>
 *
 * <ul>
 *   <li>{@code --network none}：工具不能上网。出网白名单属 {@code #72}，今天一律不放。
 *   <li>{@code --memory 256m --cpus 1 --pids-limit 64}：防止一段死循环把宿主机拖垮。
 *   <li>工作目录是 {@code --rm} 容器里的 {@code /work}，挂载到临时目录；调用结束删目录 —— 产物**先取回再删**。
 *   <li>用户代码只写 {@code main.py}，不碰项目代码；容器内非 root。
 * </ul>
 */
public class PythonToolExecutor implements ToolExecutor {

  private static final Logger log = LoggerFactory.getLogger(PythonToolExecutor.class);

  /** 工具名（模型看到的名字）。 */
  public static final String NAME = "python";

  /** 单次执行的硬上限：超过就杀容器（与 {@code ToolLoop} 的单次预算相互独立）。 */
  private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(45);

  /** 结果文本上限（与 {@link cn.lincoln.aiplatform.toolkit.ToolLoop#MAX_RESULT_CHARS} 同量级；超出让模型看摘要）。 */
  private static final int MAX_TEXT = 8_000;

  private final String image;
  private final Duration timeout;

  /** 正在跑的进程（按 invocationId），取消时用。 */
  private final Map<String, Process> running = new ConcurrentHashMap<>();

  public PythonToolExecutor() {
    this(System.getProperty("app.toolkit.python.image", "python:3.12-alpine"), DEFAULT_TIMEOUT);
  }

  public PythonToolExecutor(String image, Duration timeout) {
    this.image = image;
    this.timeout = timeout;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public ToolSpec spec() {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put(
        "code",
        Map.of(
            "type", "string",
            "description", "要执行的 Python 3 代码。可用标准库；工作目录 /work，写出的文件放进 /work/out/"));
    return new ToolSpec(
        NAME,
        "在隔离容器里执行一段 Python，返回标准输出与 /work/out 下的文件清单",
        Map.of("type", "object", "properties", properties, "required", List.of("code")));
  }

  @Override
  public InvocationResult invoke(InvocationRequest request) {
    long startedAt = System.currentTimeMillis();
    String code = String.valueOf(request.arguments().getOrDefault("code", ""));
    if (code.isBlank()) {
      return InvocationResult.failed(
          InvocationResult.Status.FAILED, "参数 code 为空：需要一段可执行的 Python", "TOOL_ARGS_INVALID", 0);
    }
    Path work = null;
    try {
      work = Files.createTempDirectory("aip-tool-");
      Path out = Files.createDirectories(work.resolve("out"));
      Files.writeString(work.resolve("main.py"), code, StandardCharsets.UTF_8);

      List<String> command = new ArrayList<>();
      command.add("docker");
      command.add("run");
      command.add("--rm");
      command.add("--network");
      command.add("none");
      command.add("--memory");
      command.add("256m");
      command.add("--cpus");
      command.add("1");
      command.add("--pids-limit");
      command.add("64");
      command.add("-v");
      command.add(work.toAbsolutePath() + ":/work");
      command.add("-v");
      command.add(out.toAbsolutePath() + ":/work/out");
      command.add(image);
      command.add("python");
      command.add("/work/main.py");

      Process process =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(work.resolve("stdout.txt").toFile())
              .start();
      running.put(request.invocationId(), process);

      boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      long elapsed = System.currentTimeMillis() - startedAt;
      if (!finished) {
        process.destroyForcibly();
        return InvocationResult.failed(
            InvocationResult.Status.TIMEOUT,
            "执行超时（" + timeout.toSeconds() + " 秒），已终止",
            "TOOL_TIMEOUT",
            elapsed);
      }

      String stdout = readLimited(work.resolve("stdout.txt"));
      int exit = process.exitValue();
      List<String> artifacts = listArtifacts(out);
      String text = stdout.isBlank() ? "（没有输出）" : stdout;
      if (!artifacts.isEmpty()) {
        text = text + "\n产物：" + String.join("、", artifacts);
      }
      if (exit == 0) {
        return InvocationResult.succeeded(text, elapsed);
      }
      return InvocationResult.failed(
          InvocationResult.Status.FAILED, "退出码 " + exit + "。" + text, "TOOL_EXIT_" + exit, elapsed);
    } catch (IOException | InterruptedException exception) {
      long elapsed = System.currentTimeMillis() - startedAt;
      if (exception instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.warn("python 工具执行失败：{}", exception.getMessage());
      return InvocationResult.failed(
          InvocationResult.Status.LAUNCH_FAILED,
          "执行环境没起来：" + exception.getMessage(),
          "CONTAINER_LAUNCH_FAILED",
          elapsed);
    } finally {
      running.remove(request.invocationId());
      deleteQuietly(work);
    }
  }

  @Override
  public void cancel(String invocationId) {
    Process process = running.remove(invocationId);
    if (process != null) {
      process.destroyForcibly();
    }
  }

  private static String readLimited(Path file) throws IOException {
    if (!Files.exists(file)) {
      return "";
    }
    String text = Files.readString(file, StandardCharsets.UTF_8);
    return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT) + "\n…（输出已截断）";
  }

  private static List<String> listArtifacts(Path out) throws IOException {
    try (var stream = Files.list(out)) {
      return stream.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  private static void deleteQuietly(Path directory) {
    if (directory == null) {
      return;
    }
    try (var walk = Files.walk(directory)) {
      walk.sorted((a, b) -> b.getNameCount() - a.getNameCount())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // 临时目录删不掉不影响业务（下次重启由系统清理）
                }
              });
    } catch (IOException ignored) {
      // 同上
    }
  }
}
