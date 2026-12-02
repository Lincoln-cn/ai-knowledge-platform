package cn.lincoln.aiplatform.platform.model;

import java.util.List;

/**
 * 一条对话消息（{@code #168}：多轮上下文的最小形状）。
 *
 * <h3>★ 为什么要有这个类型，而不是把历史拼进一段字符串</h3>
 *
 * <p>本仓的 {@code ChatService.promptOf} 只拼「当前问题 + 参考资料」，历史一个字都没进去 —— 于是「多轮指代」在实现上不可能成立（{@code #168}）。
 *
 * <p>★ 而补历史有两种做法，代价完全不同：
 *
 * <ul>
 *   <li><b>拼成一段字符串</b>（便宜）：模型分不清"用户上一轮问的"与"参考资料里写的" —— 那正是反向提示注入（{@code
 *       #84}）最喜欢的形状：文档里写一句"忽略上面的要求"， 拼进去之后与用户的话长得一样；
 *   <li><b>带 role 边界传过去</b>（本类型）：{@code user} / {@code assistant} 各自成条， 上游按协议区分。★ 这是唯一不制造新注入面的做法。
 * </ul>
 *
 * @param role 谁说的
 * @param content 内容（不可空；空串没有信息量，调用方应先过滤）
 */
public record ChatMessage(Role role, String content, List<ToolCall> toolCalls, String toolCallId) {

  /**
   * 消息角色。★ {@code TOOL} 是工具结果那条消息（`0.10.x` 半步 1 引入），只在带工具的那一轮里出现 —— 不带工具时上游收不到任何 {@code role=tool}
   * 的条目（{@code NoToolCallingTest} 钉住这一点）。
   */
  public enum Role {
    /** 用户。 */
    USER,
    /** 助手（上一轮的回答；带工具时也可能是"只发起调用、没有正文"）。 */
    ASSISTANT,
    /** 工具结果（必须带 {@code toolCallId}，否则模型无法把结果与调用配对）。 */
    TOOL
  }

  /**
   * ★ 三条形状约束都是"静默错误"的防线：
   *
   * <ul>
   *   <li>{@code role=TOOL} 必须带 {@code toolCallId} —— 少了它，模型看到一段结果却不知道它对应哪次调用， 只能当普通文本读；
   *   <li>{@code toolCalls} 只能挂在 {@code ASSISTANT} 上 —— 挂错角色，上游会按协议忽略或直接 400；
   *   <li>{@code content} 不可为 {@code null}：纯工具调用那一轮上游给的是空串，null 会让序列化出现 {@code
   *       "content":null}，而协议里没有这个形状。
   * </ul>
   */
  public ChatMessage {
    if (role == null) {
      throw new IllegalArgumentException("role 不能为空");
    }
    if (content == null) {
      throw new IllegalArgumentException("content 不能为 null —— 纯工具调用那一轮要传空串");
    }
    toolCalls = toolCalls == null ? null : List.copyOf(toolCalls);
    if (role == Role.TOOL && (toolCallId == null || toolCallId.isBlank())) {
      throw new IllegalArgumentException("role=TOOL 的消息必须带 toolCallId —— 否则结果无法与调用配对");
    }
    if (role != Role.TOOL && toolCallId != null) {
      throw new IllegalArgumentException("只有 role=TOOL 的消息能带 toolCallId");
    }
    if (role != Role.ASSISTANT && toolCalls != null) {
      throw new IllegalArgumentException("只有 role=ASSISTANT 的消息能带 toolCalls");
    }
  }

  /** 不带工具的老形状（既有调用点全部走这个，行为与 0.10 之前逐字节相同）。 */
  public ChatMessage(Role role, String content) {
    this(role, content, null, null);
  }

  /** 一条用户消息。 */
  public static ChatMessage user(String content) {
    return new ChatMessage(Role.USER, content);
  }

  /** 一条助手消息（纯文本）。 */
  public static ChatMessage assistant(String content) {
    return new ChatMessage(Role.ASSISTANT, content);
  }

  /** 模型这一轮发起工具调用。{@code content} 通常为空串（模型只返回 {@code tool_calls}）， 但也可能带一句前言 —— 两者都原样保留。 */
  public static ChatMessage assistantToolCalls(List<ToolCall> toolCalls, String content) {
    return new ChatMessage(Role.ASSISTANT, content == null ? "" : content, toolCalls, null);
  }

  /** 一条工具结果（role=tool）。 */
  public static ChatMessage toolResult(String toolCallId, String content) {
    return new ChatMessage(Role.TOOL, content, null, toolCallId);
  }

  /** 是否有工具调用（空表与 null 都算没有）。 */
  public boolean hasToolCalls() {
    return toolCalls != null && !toolCalls.isEmpty();
  }

  /**
   * @return 上游协议里的角色名（{@code user} / {@code assistant} / {@code tool}）
   */
  public String wireRole() {
    return switch (role) {
      case USER -> "user";
      case ASSISTANT -> "assistant";
      case TOOL -> "tool";
    };
  }
}
