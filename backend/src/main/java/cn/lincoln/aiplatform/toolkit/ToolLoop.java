package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.ToolCall;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.ObjectMapper;

/**
 * 工具调用循环（{@code 0.10.x} · S4）：把模型的一轮轮 {@code tool_calls} 变成一轮轮 {@code tool_result}，直到模型不再要工具。
 *
 * <p>★ <strong>为什么循环在这里、不在 {@code ChatService}</strong>：循环要回答的是"这一轮该不该继续"
 * （轮数上限、单轮调用数上限、工具不存在、超时），它是工具协议的一部分；对话层只负责把每一步
 * <strong>翻译成事件</strong>并写进流。把它写进对话层，换一个入口（调试、未来的自动化）就得抄一遍。
 *
 * <h3>★ 三条硬规则（都有对应判据）</h3>
 *
 * <ol>
 *   <li><strong>每个 {@code tool_call} 都必须有一条结果</strong> —— 包括工具不存在、超时、被取消。
 *       少一条，前端那个格子就永远停在"执行中"（{@code 13 §十二} 的静默失败形状）。
 *   <li><strong>工具名不在本轮清单时，回一条结构化错误并继续循环</strong> —— 不抛异常。抛异常会让 整轮问答失败，而模型完全可以在下一轮改用一个存在的工具。
 *   <li><strong>轮数与单轮调用数都有上限</strong>（默认 4 / 5）。超限时不再执行，用最后一次正文收尾； 没有正文时给一句固定兜底 ——
 *       <strong>不要</strong>把"循环被截断"伪装成"模型想结束"。
 * </ol>
 *
 * <h3>★ 时间</h3>
 *
 * <p>{@code timeout} 是<strong>每次模型调用</strong>的预算，不是整个循环的预算：一轮里模型可能要调 5
 * 次工具，每次工具又有自己的时限。整个问答的预算在对话层（心跳与停止按钮都按它算）。
 */
public final class ToolLoop {

  /** 默认最多几轮工具往返（模型发一次 tool_calls 算一轮）。 */
  public static final int DEFAULT_MAX_ROUNDS = 4;

  /** 默认一轮里最多执行几个工具（防止模型一次要 20 个把时间预算吃光）。 */
  public static final int DEFAULT_MAX_CALLS_PER_ROUND = 5;

  /** 同一个工具 + 完全相同的参数，最多真正执行几次；第 4 次起判为循环并返回结构化结果。 */
  static final int MAX_IDENTICAL_CALLS = 3;

  /** 交给模型的单条结果最多保留多少字符（超出部分截断，原始输出留在审计里）。 */
  public static final int MAX_RESULT_CHARS = 8_000;

  /** 轮数用尽但模型仍在要工具时的兜底正文。 */
  static final String TRUNCATED_TEXT = "这一轮用到的工具次数到了上限，先停在这里。可以换个问法，或把范围缩小一点再试。";

  private static final ObjectMapper JSON = new ObjectMapper();

  private final ChatPort chat;
  private final ToolRegistry registry;
  private final int maxRounds;
  private final int maxCallsPerRound;

  public ToolLoop(ChatPort chat, ToolRegistry registry) {
    this(chat, registry, DEFAULT_MAX_ROUNDS, DEFAULT_MAX_CALLS_PER_ROUND);
  }

  public ToolLoop(ChatPort chat, ToolRegistry registry, int maxRounds, int maxCallsPerRound) {
    if (chat == null || registry == null) {
      throw new IllegalArgumentException("ToolLoop 的模型端口与注册表都不能为空");
    }
    if (maxRounds < 1 || maxCallsPerRound < 1) {
      throw new IllegalArgumentException("轮数与单轮调用数都至少为 1");
    }
    this.chat = chat;
    this.registry = registry;
    this.maxRounds = maxRounds;
    this.maxCallsPerRound = maxCallsPerRound;
  }

  /**
   * 跑一次循环。
   *
   * <p>★ 对话由<strong>调用方</strong>拼好（含本轮问题）：这一层不做"问题长什么样"的假设 ——
   * 单轮路径要往问题里塞引用与系统提示，多轮路径的历史末尾已经是本轮问题，两种形状在这里 只要一句 {@code conversation} 就能表达，拼法留在对话层（它知道 {@code
   * promptOf} 的口径）。
   *
   * @param modelId 对话模型
   * @param conversation 按时间正序的完整对话（最后一条是本轮用户消息；至少一条）
   * @param tools 本轮允许声明给模型的工具（非空 —— 空表时调用方不该进到这里）
   * @param scope 当前用户的可见范围（工具权限过滤）
   * @param subjectId 发起人（进审计与产物归属）
   * @param clearance 调用时的密级上限快照
   * @param conversationId 所属会话（可空）
   * @param timeout 每次模型调用的预算
   * @param listener 每一步的回调（对话层用它写 {@code tool_call}/{@code tool_result} 事件）
   */
  public Result run(
      UUID modelId,
      List<ChatMessage> conversation,
      List<ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      Duration timeout,
      Listener listener) {
    return run(
        modelId,
        conversation,
        tools,
        scope,
        subjectId,
        clearance,
        conversationId,
        List.of(),
        timeout,
        listener,
        () -> false);
  }

  /**
   * 跑一次循环（带知识库范围、不判停止）。
   *
   * <p>★ 与下面的 11 参重载的区别只有 {@code stopRequested}：单测与"不需要中途停"的调用方用它， 免得每次都写一个永远返回 {@code false} 的
   * lambda。
   */
  public Result run(
      UUID modelId,
      List<ChatMessage> conversation,
      List<ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      Duration timeout,
      Listener listener) {
    return run(
        modelId,
        conversation,
        tools,
        scope,
        subjectId,
        clearance,
        conversationId,
        kbIds,
        timeout,
        listener,
        () -> false);
  }

  /**
   * 跑一次循环（带停止判定）。
   *
   * <p>★ <strong>停止要能打断正在跑的工具</strong>：只在轮与轮之间检查是不够的 —— 一个 Python 工具可能 跑满 45
   * 秒，用户点了停止却要等它跑完，产物与事件都会晚到。所以执行期间起一个守护线程轮询 {@code stopRequested}，为真时调 {@link
   * ToolExecutor#cancel}，让阻塞的 {@code invoke} 尽快返回 {@code CANCELLED}。
   *
   * @param stopRequested 每次调用前/执行中轮询（{@code true} = 用户已停止）
   * @param kbIds 这一轮对话绑定的知识库（图谱类工具据此决定查哪些库；不需要时传空列表）
   */
  public Result run(
      UUID modelId,
      List<ChatMessage> conversation,
      List<ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      Duration timeout,
      Listener listener,
      BooleanSupplier stopRequested) {
    if (tools == null || tools.isEmpty()) {
      throw new IllegalArgumentException("没有工具就不该进 ToolLoop（调用方应先走普通补全）");
    }
    if (conversation == null || conversation.isEmpty()) {
      throw new IllegalArgumentException("对话不能为空 —— 至少要有本轮用户消息");
    }
    List<ChatMessage> messages = new ArrayList<>(conversation);

    List<Step> steps = new ArrayList<>();
    // ★ 循环检测按「工具名 + 原始参数」计数：模型反复用同一参数撞同一个工具时，
    //   不能让它把轮数/时间预算耗在无意义的重复上（判据 ③）。
    Map<String, Integer> seenCalls = new LinkedHashMap<>();
    String lastText = "";
    String finishReason = null;
    int round = 0;
    // ★ 多轮的用量要累加：只记末轮会少算前几轮的工具往返（S5 的审计与成本口径按这个数）
    int promptTokens = 0;
    int completionTokens = 0;
    boolean usageReported = false;
    boolean stopped = false;
    while (round < maxRounds) {
      if (stopRequested.getAsBoolean()) {
        // ★ 上一轮的每个 tool_call 都已有结果（执行完或补齐），这里只需停止后续轮次
        stopped = true;
        break;
      }
      round++;
      long modelStartedAt = System.nanoTime();
      LoopReply reply = chat.complete(modelId, messages, tools, timeout);
      long modelElapsedMs = (System.nanoTime() - modelStartedAt) / 1_000_000L;
      listener.onModelReply(
          round,
          modelElapsedMs,
          reply.usage() == null ? null : reply.usage().promptTokens(),
          reply.usage() == null ? null : reply.usage().completionTokens());
      lastText = reply.text();
      finishReason = reply.finishReason();
      if (reply.usage() != null && reply.usage().promptTokens() != null) {
        promptTokens += reply.usage().promptTokens();
        completionTokens += reply.usage().completionTokens();
        usageReported = true;
      }
      if (!reply.hasToolCalls()) {
        return new Result(
            lastText,
            steps,
            finishReason,
            false,
            round,
            usage(usageReported, promptTokens, completionTokens));
      }

      messages.add(ChatMessage.assistantToolCalls(reply.toolCalls(), reply.text()));
      int seq = 0;
      for (ToolCall call : reply.toolCalls()) {
        if (seq >= maxCallsPerRound) {
          // ★ 超限也要有结果：补一条"未执行"，否则这一条在前端永远转圈
          Step skipped =
              new Step(
                  call.id(),
                  call.name(),
                  "NOT_EXECUTED",
                  "本轮工具次数到了上限（" + maxCallsPerRound + " 个），这个没有执行。",
                  false,
                  0L);
          steps.add(skipped);
          messages.add(ChatMessage.toolResult(call.id(), skipped.content()));
          seq++;
          continue;
        }
        if (stopRequested.getAsBoolean()) {
          Step cancelled =
              new Step(call.id(), call.name(), "CANCELLED", "已停止，这个工具没有执行。", false, 0L);
          steps.add(cancelled);
          messages.add(ChatMessage.toolResult(call.id(), cancelled.content()));
          listener.onResult(cancelled);
          seq++;
          continue;
        }
        String fingerprint = call.name() + "\u0000" + call.arguments();
        int repeats = seenCalls.merge(fingerprint, 1, Integer::sum);
        if (repeats > MAX_IDENTICAL_CALLS) {
          listener.onCall(call.id(), call.name(), call.arguments(), seq);
          Step looped =
              new Step(
                  call.id(),
                  call.name(),
                  "LOOP_DETECTED",
                  "同一个工具用完全相同的参数已经执行了 " + MAX_IDENTICAL_CALLS + " 次，这次不再执行。请换参数或换工具。",
                  false,
                  0L);
          steps.add(looped);
          messages.add(ChatMessage.toolResult(call.id(), looped.content()));
          listener.onResult(looped);
          seq++;
          continue;
        }
        Step step =
            execute(
                call,
                tools,
                scope,
                subjectId,
                clearance,
                conversationId,
                kbIds,
                seq,
                listener,
                stopRequested);
        steps.add(step);
        messages.add(ChatMessage.toolResult(call.id(), step.content()));
        seq++;
      }
    }

    // ★ 停止：用最后一段正文收尾；还没有正文时给一句固定话（不是"模型讲完了"，用户知道是自己停的）
    if (stopped) {
      return new Result(
          lastText == null || lastText.isBlank() ? "已停止。" : lastText,
          steps,
          finishReason,
          false,
          round,
          usage(usageReported, promptTokens, completionTokens));
    }
    // ★ 轮数用尽仍在要工具：不再执行，用最后一次正文收尾（没有正文时给固定兜底）
    return new Result(
        lastText == null || lastText.isBlank() ? TRUNCATED_TEXT : lastText,
        steps,
        finishReason,
        true,
        round,
        usage(usageReported, promptTokens, completionTokens));
  }

  /** 上游没报过用量就返回 {@code null}（"没报"与"报了 0"不能混为一谈）。 */
  private static ChatPort.Completion usage(
      boolean reported, int promptTokens, int completionTokens) {
    return reported ? new ChatPort.Completion("", promptTokens, completionTokens) : null;
  }

  private Step execute(
      ToolCall call,
      List<ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      int seq,
      Listener listener,
      BooleanSupplier stopRequested) {
    listener.onCall(call.id(), call.name(), call.arguments(), seq);
    long startedAt = System.nanoTime();

    ToolExecutor executor = registry.resolve(call.name(), scope);
    if (executor == null) {
      long ms = elapsedMs(startedAt);
      String content = "没有名为「" + call.name() + "」的工具（本轮可用：" + availableNames(tools) + "）。";
      Step step = new Step(call.id(), call.name(), "NOT_FOUND", content, false, ms);
      listener.onResult(step);
      return step;
    }

    Map<String, Object> arguments = parseArguments(call.arguments());
    InvocationRequest request =
        new InvocationRequest(
            call.id(), call.name(), arguments, subjectId, clearance, conversationId, kbIds);
    InvocationResult result;
    Thread watcher = startCancelWatcher(call.id(), executor, stopRequested);
    try {
      result = executor.invoke(request);
    } catch (RuntimeException e) {
      // ★ 执行器约定不抛，但实现可能违约：兜住它，仍然产出一条结果（否则前端少一格）
      result =
          InvocationResult.failed(
              InvocationResult.Status.FAILED,
              "工具执行异常：" + e.getMessage(),
              "TOOL_EXECUTOR_ERROR",
              elapsedMs(startedAt));
    } finally {
      watcher.interrupt();
    }
    long ms = result.durationMs() > 0 ? result.durationMs() : elapsedMs(startedAt);
    String text = result.text() == null ? "" : result.text();
    boolean truncated = text.length() > MAX_RESULT_CHARS;
    if (truncated) {
      text = text.substring(0, MAX_RESULT_CHARS) + "…（结果过长，已截断）";
    }
    if (text.isEmpty()) {
      text =
          result.status() == InvocationResult.Status.SUCCEEDED
              ? "（工具没有输出）"
              : "工具「" + call.name() + "」失败（" + result.errorCode() + "）";
    }
    Step step =
        new Step(
            call.id(),
            call.name(),
            result.status().name(),
            text,
            truncated,
            ms,
            result.artifacts());
    listener.onResult(step);
    return step;
  }

  /**
   * 执行期间盯住停止信号：为真就取消这次调用。
   *
   * <p>★ 为什么需要它：{@code invoke} 是同步阻塞的（Python 可能跑满 45 秒）。只在轮与轮之间检查停止， 用户要等工具跑完才能停 ——
   * 那时产物与事件都已经产生，停止就成了"事后按钮"。守护线程每 100ms 轮询一次， 命中后调 {@link ToolExecutor#cancel}（执行器据此终止进程/容器）。
   *
   * <p>★ 调用返回时 {@code interrupt()} 它：正常结束时不需要它继续跑（守护线程即使漏掉也只是空转 100ms，不会泄漏）。
   */
  private static Thread startCancelWatcher(
      String callId, ToolExecutor executor, BooleanSupplier stopRequested) {
    Thread watcher =
        new Thread(
            () -> {
              try {
                while (!stopRequested.getAsBoolean()) {
                  Thread.sleep(100);
                }
              } catch (InterruptedException interrupted) {
                // 正常路径：invoke 已返回，不需要再取消
                return;
              }
              executor.cancel(callId);
            },
            "tool-cancel-watcher");
    watcher.setDaemon(true);
    watcher.start();
    return watcher;
  }

  /**
   * 本轮可用的工具名（给模型看的"你能用哪些"）。
   *
   * <p>★ 用调用方传进来的 {@code tools}，而不是再查一次注册表：清单已经在构造这次请求时 过了一遍模型维度与权限维度，再查一次可能得到不同的结果（例如权限刚变），
   * 而模型这一轮该看到的正是发给它的那份。
   */
  private static String availableNames(List<ToolSpec> tools) {
    return tools.stream().map(ToolSpec::name).reduce((a, b) -> a + "、" + b).orElse("（无）");
  }

  private static long elapsedMs(long startedAt) {
    return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000L);
  }

  private static Map<String, Object> parseArguments(String raw) {
    if (raw == null || raw.isBlank()) {
      return Map.of();
    }
    try {
      var node = JSON.readTree(raw);
      if (!node.isObject()) {
        return Map.of();
      }
      Map<String, Object> values = new LinkedHashMap<>();
      node.properties().forEach(entry -> values.put(entry.getKey(), javaValue(entry.getValue())));
      return values;
    } catch (Exception e) {
      // ★ 参数不是 JSON 时不抛：回一个空参让它照常执行（工具自己会报参数错），
      //   而不是让整轮问答因为"模型写坏了 JSON"直接失败
      return Map.of();
    }
  }

  /**
   * JSON 节点转成执行器能直接用的 Java 值。
   *
   * <p>★ 不能直接把 {@code JsonNode} 塞进参数表：执行器拿到的 {@code text} 会变成带引号的 {@code "\"你好\""}（节点 {@code
   * toString()} 的形状），回显出来就是错的。
   */
  private static Object javaValue(Object node) {
    return JSON.convertValue(node, Object.class);
  }

  /** 一步的读数（对话层把它翻成 {@code tool_result} 事件）。 */
  public record Step(
      String callId,
      String toolName,
      String status,
      String content,
      boolean truncated,
      long durationMs,
      List<Artifact> artifacts) {

    public Step {
      artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
    }

    /** 兼容旧调用（没有产物）。 */
    public Step(
        String callId,
        String toolName,
        String status,
        String content,
        boolean truncated,
        long durationMs) {
      this(callId, toolName, status, content, truncated, durationMs, List.of());
    }
  }

  /** 一次循环的终态。 */
  public record Result(
      String text,
      List<Step> steps,
      String finishReason,
      boolean truncated,
      int rounds,
      ChatPort.Completion usage) {

    public Result {
      text = text == null ? "" : text;
      steps = steps == null ? List.of() : List.copyOf(steps);
    }
  }

  /** 每一步的回调（{@code onCall} 先于 {@code onResult}，同一 {@code callId} 一一配对）。 */
  public interface Listener {

    void onCall(String callId, String toolName, String args, int seq);

    void onResult(Step step);

    /**
     * 每轮模型调用结束（{@code C6}）：链路页用它画 LLM 段。
     *
     * <p>★ 默认空实现 —— 已有调用方（单测、调试）不用为一个观测钩子改签名； 工具循环仍是唯一知道 "这轮模型调了多久"的地方，所以时间必须在这里取。
     */
    default void onModelReply(
        int round, long durationMs, Integer promptTokens, Integer completionTokens) {}

    /** 什么都不做的实现（单元测试与"只要结果不要事件"的调用方用）。 */
    static Listener noop() {
      return new Listener() {
        @Override
        public void onCall(String callId, String toolName, String args, int seq) {}

        @Override
        public void onResult(Step step) {}
      };
    }
  }
}
