package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 目标驱动的多步执行（0.11.0）——「给一个目标，模型自己拆步骤、逐步推进」。
 *
 * <p>★ 它与 {@link ToolLoop} 的分工：{@code ToolLoop} 是<strong>一轮问答里的工具往返</strong>（≤4 次，模型每轮要么调工具要么给答案）；
 * {@code AgentLoop} 是它外面的一层<strong>任务</strong>：先把目标拆成步骤清单，再带着清单跑工具循环，最后汇总。
 * 多出来的两件事就是「计划」与「任务状态」，其余全部复用（{@code ToolExecutor}、{@code tk_tool_invocation}、 {@code
 * tk_artifact}、{@code tool_call}/{@code tool_result} 两帧、停止信号）。
 *
 * <p>★ 为什么不直接让 {@code ToolLoop} 多跑几轮就当 Agent：那样<strong>没有"计划"这个可展示、可审计的中间物</strong>，
 * 用户看到的只是"工具被调用了好几次"，无从判断它是否在按一个思路推进；也拿不到「第 3/8 步」这样的进度。
 *
 * <p>★ 计划失败一律降级为空计划（不抛）：一次额外的模型调用换不来计划时，正确动作是"照常把这一轮答完"， 而不是让整个任务失败 —— 计划是增强，不是前提。
 */
public final class AgentLoop {

  /** 计划提示：只要求"一行一步"，不要求 JSON —— 多一层格式解析就多一种失败面。 */
  private static final String PLAN_PROMPT =
      """
      你要完成下面的目标。先把完成它需要的步骤列成一个清单，一行一步，最多 %d 步。
      只输出步骤清单，不要解释、不要编号以外的前后缀。

      目标：%s
      """;

  /** 执行提示：把计划与"何时收尾"的边界讲清楚，避免模型无限调用工具。 */
  private static final String AGENT_PROMPT =
      """
      你是一个会分步完成任务的智能体。
      下面是你为这次任务拆出的步骤（可能为空；为空时按你判断的最小步骤推进）：
      %s

      规则：
      1. 按步骤推进，每一步需要数据时调用工具；不要把"工具调用"当成回答。
      2. 已有信息足够时直接给出最终答案，不要为了用完步骤而继续调用工具。
      3. 工具返回失败时，在最终答案里说明哪一步失败、影响是什么，不要假装成功。
      4. 最终答案要能独立读懂：包含关键结论、依据与仍未完成的部分。
      """;

  /** 续跑提示：明确"计划已经存在、不要重新规划"，并告诉它只做剩下的。 */
  private static final String RESUME_PROMPT =
      """
      这是同一个任务在上一轮已经形成的计划（不要重新规划）：
      %s

      规则：
      1. 从断点接着执行：已经完成的步骤不要重复。
      2. 每一步需要数据时调用工具；不要把"工具调用"当成回答。
      3. 工具返回失败时，在最终答案里说明哪一步失败、影响是什么。
      4. 最终答案要能独立读懂：包含关键结论、依据与仍未完成的部分。
      """;

  private static final Pattern STEP_LINE =
      Pattern.compile("^\\s*(?:[（(]?\\d+[.、)）]|[-*•])\\s*(.+?)\\s*$");

  private final ChatPort chat;
  private final ToolLoop toolLoop;

  public AgentLoop(ChatPort chat, ToolLoop toolLoop) {
    this.chat = chat;
    this.toolLoop = toolLoop;
  }

  /**
   * 跑一次任务。
   *
   * @param goal 用户给的目标（本轮问题）
   * @param history 之前的多轮对话（按时间正序；不含本轮）
   * @param maxSteps 计划与进度用的步数上限（只截断计划行；真正的工具往返上限仍在 {@link ToolLoop}）
   */
  public Result run(
      UUID modelId,
      String goal,
      List<ChatMessage> history,
      List<ToolProvider.ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      Duration timeout,
      Duration totalTimeout,
      int maxSteps,
      ToolLoop.Listener listener,
      BooleanSupplier stopRequested) {
    long deadline = deadlineOf(totalTimeout);
    java.util.concurrent.atomic.AtomicBoolean timedOut =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    BooleanSupplier effectiveStop = deadlineStop(stopRequested, deadline, timedOut);
    Duration callTimeout = remainingTimeout(timeout, deadline);
    String plan = effectiveStop.getAsBoolean() ? "" : planOf(modelId, goal, callTimeout, maxSteps);

    List<ChatMessage> messages = new ArrayList<>();
    messages.add(ChatMessage.user(AGENT_PROMPT.formatted(plan.isBlank() ? "（空）" : plan)));
    if (history != null) {
      messages.addAll(history);
    }
    messages.add(ChatMessage.user(goal));

    ToolLoop.Result loop =
        toolLoop.run(
            modelId,
            messages,
            tools,
            scope,
            subjectId,
            clearance,
            conversationId,
            kbIds,
            callTimeout,
            listener,
            effectiveStop);
    return new Result(plan, timedOutResult(loop, timedOut, totalTimeout));
  }

  /**
   * 从暂停处续跑（{@code 0.11.0 · A6}）。
   *
   * <p>★ 与 {@link #run} 的唯一差别：<strong>不重新规划</strong>，直接用上一轮留在 {@code tk_task.plan_text} 里的计划 ——
   * 重新规划会把"已经执行过、可能已经产生副作用"的步骤再走一遍，也可能因为模型两轮的温度差异给出另一套步骤， 用户看到的进度会跳回第一步。
   *
   * <p>★ 计划以 user 消息给出（与 {@link #run} 里的 {@code AGENT_PROMPT} 同一档）：上游对 system 消息的位置与
   * 条数有各自的要求，这里不引入新的位置假设。
   *
   * @param plan 上一轮形成的计划全文（空串 = 没有可续的计划，调用方应改走 {@link #run}）
   */
  public Result resume(
      UUID modelId,
      String goal,
      String plan,
      List<ChatMessage> history,
      List<ToolProvider.ToolSpec> tools,
      ScopeFilter scope,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId,
      List<UUID> kbIds,
      Duration timeout,
      Duration totalTimeout,
      int maxSteps,
      ToolLoop.Listener listener,
      BooleanSupplier stopRequested) {
    long deadline = deadlineOf(totalTimeout);
    java.util.concurrent.atomic.AtomicBoolean timedOut =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    BooleanSupplier effectiveStop = deadlineStop(stopRequested, deadline, timedOut);
    Duration callTimeout = remainingTimeout(timeout, deadline);
    List<ChatMessage> messages = new ArrayList<>();
    messages.add(ChatMessage.user(RESUME_PROMPT.formatted(plan.isBlank() ? "（空）" : plan)));
    if (history != null) {
      messages.addAll(history);
    }
    messages.add(ChatMessage.user(goal));

    ToolLoop.Result loop =
        toolLoop.run(
            modelId,
            messages,
            tools,
            scope,
            subjectId,
            clearance,
            conversationId,
            kbIds,
            callTimeout,
            listener,
            effectiveStop);
    return new Result(plan, timedOutResult(loop, timedOut, totalTimeout));
  }

  /** 拆计划；任何失败（模型不可用、超时、格式不对）都返回空串，调用方按"没有计划"继续。 */
  private String planOf(UUID modelId, String goal, Duration timeout, int maxSteps) {
    try {
      var reply =
          chat.complete(
              modelId,
              List.of(ChatMessage.user(PLAN_PROMPT.formatted(Math.max(1, maxSteps), goal))),
              List.of(),
              timeout);
      return parseSteps(reply.text(), Math.max(1, maxSteps));
    } catch (RuntimeException ex) {
      return "";
    }
  }

  /** 只认「行首有编号或项目符号」的行；识别不出任何步骤时返回空串（不把整段废话当计划）。 */
  private static String parseSteps(String text, int maxSteps) {
    if (text == null || text.isBlank()) {
      return "";
    }
    List<String> steps = new ArrayList<>();
    for (String line : text.split("\\R")) {
      Matcher m = STEP_LINE.matcher(line);
      if (m.matches()) {
        String step = m.group(1).trim();
        if (!step.isEmpty()) {
          steps.add(step);
        }
        if (steps.size() >= maxSteps) {
          break;
        }
      }
    }
    if (steps.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < steps.size(); i++) {
      sb.append(i + 1).append(". ").append(steps.get(i));
      if (i < steps.size() - 1) {
        sb.append('\n');
      }
    }
    return sb.toString();
  }

  private static long deadlineOf(Duration totalTimeout) {
    if (totalTimeout == null || totalTimeout.isZero() || totalTimeout.isNegative()) {
      return Long.MAX_VALUE;
    }
    return System.nanoTime() + totalTimeout.toNanos();
  }

  private static BooleanSupplier deadlineStop(
      BooleanSupplier stopRequested,
      long deadline,
      java.util.concurrent.atomic.AtomicBoolean timedOut) {
    return () -> {
      if (stopRequested.getAsBoolean()) {
        return true;
      }
      if (deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0) {
        timedOut.set(true);
        return true;
      }
      return false;
    };
  }

  private static Duration remainingTimeout(Duration timeout, long deadline) {
    if (deadline == Long.MAX_VALUE) {
      return timeout;
    }
    long remaining = deadline - System.nanoTime();
    if (remaining <= 0) {
      return Duration.ofMillis(1);
    }
    Duration left = Duration.ofNanos(remaining);
    return left.compareTo(timeout) < 0 ? left : timeout;
  }

  private static ToolLoop.Result timedOutResult(
      ToolLoop.Result loop,
      java.util.concurrent.atomic.AtomicBoolean timedOut,
      Duration totalTimeout) {
    if (!timedOut.get()) {
      return loop;
    }
    return new ToolLoop.Result(
        "任务已超过总时长（" + Math.max(1, totalTimeout.toSeconds()) + " 秒），已停止。",
        loop.steps(),
        "timeout",
        false,
        loop.rounds(),
        loop.usage());
  }

  /** 一次任务的结果：计划（可为空）+ 工具循环的终态（正文、步骤、用量）。 */
  public record Result(String plan, ToolLoop.Result loop) {

    public Result {
      plan = plan == null ? "" : plan;
    }
  }
}
