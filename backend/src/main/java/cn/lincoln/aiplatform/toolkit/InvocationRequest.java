package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一次工具调用的入参（<strong>身份显式传入，不读线程上下文</strong>）。
 *
 * <p>★ 为什么 {@code subjectId} 与 {@code clearance} 是参数而不是从 {@code ThreadLocal} 里取：本项目栽过这个坑 ——
 * 流式问答在<strong>模型线程</strong>与<strong>心跳线程</strong>上都会写事件，工具执行又可能跑在另一条线程上；
 * 上下文一旦绑在线程上，就会出现"审计里记了错误的人"或"过期的密级"这类<strong>看起来正常、实际越权</strong>的读数。
 *
 * <p>★ {@code conversationId} 可空：工具也能被"不挂在会话上"的路径调用（例如将来的调试入口）。
 *
 * @param invocationId 本次调用的 id（与 {@code ToolCall.id()} 配对，也与审计、产物、事件三处共用）
 * @param toolName 工具名（与 {@code ToolProvider.ToolSpec.name()} 逐字相同）
 * @param arguments 实参（形状与 {@code ToolSpec.parameters} 的 JSON Schema 对应）
 * @param subjectId 发起人
 * @param clearance 调用发生时的密级上限（不是"用户此刻的密级"——快照，供审计对账）
 * @param conversationId 所属会话，可空
 * @param kbIds 这一轮对话绑定的知识库（图谱类工具据此决定查哪些库；没有绑库时为空列表）
 */
public record InvocationRequest(
    String invocationId,
    String toolName,
    Map<String, Object> arguments,
    UUID subjectId,
    ClassificationLevel clearance,
    UUID conversationId,
    List<UUID> kbIds) {

  /** 兼容旧调用方：没有知识库上下文的路径（单测、调试入口）按"没绑库"处理。 */
  public InvocationRequest(
      String invocationId,
      String toolName,
      Map<String, Object> arguments,
      UUID subjectId,
      ClassificationLevel clearance,
      UUID conversationId) {
    this(invocationId, toolName, arguments, subjectId, clearance, conversationId, List.of());
  }

  public InvocationRequest {
    kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
    if (invocationId == null || invocationId.isBlank()) {
      throw new IllegalArgumentException("invocationId 不能为空 —— 产物、审计、事件三处都靠它对账");
    }
    if (toolName == null || toolName.isBlank()) {
      throw new IllegalArgumentException("toolName 不能为空");
    }
    if (arguments == null) {
      throw new IllegalArgumentException("arguments 不能为 null —— 没有参数时传空 Map，不要用 null 表达'没有'");
    }
    if (subjectId == null) {
      throw new IllegalArgumentException("subjectId 不能为空 —— 身份显式传入是这套接口的前提");
    }
    if (clearance == null) {
      throw new IllegalArgumentException("clearance 不能为空 —— 审计要记'调用那一刻'的密级");
    }
  }
}
