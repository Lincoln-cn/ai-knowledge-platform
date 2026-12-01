package cn.lincoln.aiplatform.platform.model;

import java.util.List;

/**
 * 一次「可能带工具调用」的补全结果（`0.10.x` 半步 1 · S2）。
 *
 * <p>★ <strong>为什么不复用 {@link ChatPort.Completion}</strong>：那个类型只装"正文 + 用量"，
 * 而这一轮最关键的事实可能是<strong>正文为空、模型只发了 {@code tool_calls}</strong>。用 {@code String} 或 {@code Completion}
 * 表达这件事，会把"它要调工具"读成"它没说话"—— 这是本项目头号病（静默失败）的形状。
 *
 * <p>★ <strong>{@code finishReason} 保留上游原值</strong>（{@code stop} / {@code tool_calls} / {@code
 * content_filter} / {@code refusal}）：调用方据此判断"要不要继续循环"与"这轮为什么结束"， 而不是靠"正文是不是空"去猜。
 *
 * @param text 正文（纯工具调用那一轮为空串，不是 null）
 * @param toolCalls 模型发起的工具调用（没有时为空表，不是 null）
 * @param finishReason 上游给的结束原因（可为 null：兜底路径不保证有）
 * @param usage 用量读数（没有读数时为 {@link ChatPort.Completion#withoutUsage} 的语义）
 */
public record LoopReply(
    String text, List<ToolCall> toolCalls, String finishReason, ChatPort.Completion usage) {

  public LoopReply {
    text = text == null ? "" : text;
    toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
  }

  /** 一次纯文本回复（没有工具调用）。 */
  public static LoopReply text(String text, ChatPort.Completion usage) {
    return new LoopReply(text, List.of(), null, usage);
  }

  /** 从一次普通补全的结果构造（不带工具时与旧路径等价）。 */
  public static LoopReply text(ChatPort.Completion completion) {
    return new LoopReply(completion.text(), List.of(), null, completion);
  }

  /** 模型这一轮要不要调工具。 */
  public boolean hasToolCalls() {
    return !toolCalls.isEmpty();
  }
}
