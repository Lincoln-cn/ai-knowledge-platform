package cn.lincoln.aiplatform.platform.workflow;

import java.util.List;
import java.util.UUID;

/**
 * 真实对话里跑编排应用的端口（0.19.1 C）。
 *
 * <p>★ 为什么是端口：图、编译器和执行器都住在 {@code assistant}；会话只能依赖 {@code platform}。把这条能力做成一个窄接口，会话侧只认识「跑一次 /
 * 从暂停点接着跑」 和「要不要表单」，不认识节点、计划或 {@code WorkflowFormSpec}。
 */
public interface WorkflowConversationPort {

  /** 跑一次已发布的工作流。 */
  Execution run(UUID appId, UUID conversationId, String input);

  /** 从暂停点接着跑；调用方必须先校验这次执行属于当前会话。 */
  Execution resume(UUID appId, UUID executionId, String answer, boolean skip);

  /**
   * 一次执行的结果。
   *
   * @param ok 跑完了且没暂停
   * @param error 失败原因（ok=false 且不是 paused 时非空）
   * @param output 最终回答（可能为空串）
   * @param paused 是否停在人工节点
   * @param executionId 本次执行 id（暂停时给恢复用）
   * @param form 暂停节点要求填的表单；不是表单节点时为 null
   */
  record Execution(
      boolean ok,
      String error,
      String output,
      boolean paused,
      UUID executionId,
      Form form,
      String pausedType) {}

  /** 表单说明（只做展示与收集，校验在恢复侧）。 */
  record Form(String nodeId, String title, String description, List<Field> fields) {

    public record Field(
        String key,
        String label,
        String type,
        boolean required,
        String placeholder,
        List<String> options) {}
  }
}
