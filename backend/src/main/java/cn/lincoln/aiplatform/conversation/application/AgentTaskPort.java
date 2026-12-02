package cn.lincoln.aiplatform.conversation.application;

import java.util.UUID;

/**
 * 智能体任务的留痕（{@code 0.11.0}）。
 *
 * <p>★ 与 {@link ToolInvocationPort} 同一口径：<strong>过程态留在业务表</strong>（{@code tk_task} 从 RUNNING
 * 到终态），<strong>审计只写终态</strong> —— 审计表是只追加的不可改记录，两段都写会让同一个任务在审计里出现两次， 且"发起"那一条永远无法回答"结果如何"。
 *
 * <p>★ 失败只记日志、不抛出：任务留痕是运行读数，不拖死问答。审计那一条在 {@code finish} 里单独写， 仍然走 {@code AuditLogPort} 的严格方向。
 */
public interface AgentTaskPort {

  /**
   * 任务开始：落一行 RUNNING。
   *
   * @param goal 用户这一轮的目标（原话；任务表的 {@code goal} 列）
   * @return 任务主键；拿不到也返回一个 id（后续 {@code finish} 会按它更新，更新不到只是少一行读数）
   */
  UUID start(UUID conversationId, UUID assistantId, String goal, UUID subjectId);

  /**
   * 任务到达终态：更新状态/结果/步骤数/计划全文，并写一条 {@code agent.task} 审计。
   *
   * @param status {@code SUCCEEDED} / {@code FAILED} / {@code CANCELLED}
   * @param plan 计划全文（模型拆出来的步骤；空串表示没拿到计划）
   */
  void finish(
      UUID taskId, String status, String resultText, String errorCode, int stepCount, String plan);
}
