package cn.lincoln.aiplatform.conversation.application;

import java.util.UUID;

/**
 * 工具调用的留痕端口（{@code 0.10.x} · S5）。
 *
 * <p>★ <strong>为什么单独一个端口，而不是直接写审计</strong>：一次调用有「发起 → 终态」两段， 而审计表是只追加、带 trigger 的不可改记录 ——
 * 状态机放不进去。这个端口管 {@code tk_tool_invocation}， 审计只管"终态下的那一条"（{@code tool.invoke}）。
 *
 * <p>★ <strong>失败不阻断问答</strong>：留痕失败只记日志，不让这一轮失败 —— 否则"日志表满"会把问答拖死。 这与 {@code AuditLogPort}
 * 的"写入与业务同事务"是**两种不同的东西**：审计是合规要求，工具调用记录是运行读数。
 */
public interface ToolInvocationPort {

  /**
   * 记一条"发起"。
   *
   * @return 本次调用的主键（终态时用）
   */
  UUID start(String callId, UUID conversationId, String toolName, String args, UUID subjectId);

  /** 更新终态，并按终态补一条审计（{@code tool.invoke}）。 */
  void finish(
      UUID invocationId,
      String status,
      String text,
      String errorCode,
      long durationMs,
      UUID subjectId);
}
