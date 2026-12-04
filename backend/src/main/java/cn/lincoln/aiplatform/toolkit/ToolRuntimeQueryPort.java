package cn.lincoln.aiplatform.toolkit;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 工具运行读数（{@code 0.10.x} · S6 的只读侧）。
 *
 * <p>★ 为什么单独一个端口、而不是让页面层直接注入 {@code JdbcTemplate}：读的人只想问「最近跑了什么、 成功几笔、产物在哪」，而表结构（{@code
 * tk_tool_invocation} / {@code tk_artifact}）是 toolkit 模块的 内部形状 —— 调用方依赖接口，表怎么改都只影响这个实现。
 *
 * <p>本端口只读：运行读数属于观测，不该反向成为写路径。
 */
public interface ToolRuntimeQueryPort {

  /**
   * 汇总读数。
   *
   * @return 总数、成功、失败（含超时/取消/起不来）、执行中、产物数
   */
  Summary summary(Instant since);

  /**
   * 最近的工具调用。
   *
   * @param limit 条数（调用方负责夹到 1–200）
   * @return 时间倒序
   */
  List<ToolInvocationRow> recentInvocations(int limit, Instant since);

  /**
   * 最近的产物。
   *
   * @param limit 条数（调用方负责夹到 1–200）
   * @return 时间倒序
   */
  List<ArtifactRow> recentArtifacts(int limit, Instant since);

  /**
   * 最近的智能体任务（{@code 0.11.0} · A5）。
   *
   * @param limit 条数（调用方负责夹到 1–200）
   * @return 时间倒序
   */
  List<TaskRow> recentTasks(int limit, Instant since);

  /**
   * 与工具/产物相关的最近审计（0.13.0 · D2 的第四段）。
   *
   * <p>★ 只取两个动作：{@code tool.invoke} 与 {@code artifact.download}。运行页回答的是「这条链路发生过什么」，
   * 不是「全平台谁改了什么」——后者在审计页，两处不是同一个问题，不合并成一张表。
   *
   * @param limit 条数（调用方负责夹到 1–200）
   * @return 时间倒序
   */
  List<AuditRow> recentAudits(int limit, Instant since);

  /**
   * 汇总。
   *
   * @param total 总调用数
   * @param succeeded 成功
   * @param failed 失败（FAILED / TIMEOUT / CANCELLED / LAUNCH_FAILED）
   * @param running 执行中
   * @param artifacts 产物数
   */
  record Summary(long total, long succeeded, long failed, long running, long artifacts) {}

  /**
   * 一条工具调用。
   *
   * @param id 调用主键
   * @param conversationId 所属会话
   * @param toolName 工具名
   * @param status 六态之一
   * @param resultText 结果正文（失败时是错误说明）
   * @param errorCode 失败码（成功为空）
   * @param durationMs 耗时（执行中为空）
   * @param startedAt 发起时间
   */
  record ToolInvocationRow(
      UUID id,
      UUID conversationId,
      String toolName,
      String status,
      String resultText,
      String errorCode,
      Long durationMs,
      Instant startedAt) {}

  /**
   * 一条智能体任务。
   *
   * @param id 任务 id（与 SSE 的 {@code task.taskId} 同一个值，便于从对话跳到运维页）
   * @param conversationId 所属会话
   * @param goal 目标（用户原话）
   * @param status 五态之一
   * @param stepCount 已执行步数（工具调用条数）
   * @param planSteps 计划步数（{@code plan_text} 的行数；没拿到计划为 0）
   * @param createdAt 任务开始时间
   */
  record TaskRow(
      UUID id,
      UUID conversationId,
      String goal,
      String status,
      int stepCount,
      int toolCalls,
      int planSteps,
      Instant createdAt) {}

  /**
   * 一个产物。
   *
   * @param id 产物主键
   * @param conversationId 所属会话（下载时按它校验归属）
   * @param name 文件名
   * @param mediaType 媒体类型
   * @param sizeBytes 字节数
   * @param createdAt 落库时间
   */
  record ArtifactRow(
      UUID id,
      UUID conversationId,
      String name,
      String mediaType,
      long sizeBytes,
      Instant createdAt) {}

  /**
   * 一条运行侧审计。
   *
   * @param id 审计主键
   * @param action 动作码（{@code tool.invoke} / {@code artifact.download}）
   * @param resourceType 资源类型（{@code TOOL_INVOCATION} / {@code ARTIFACT}）
   * @param resourceId 资源主键
   * @param actorName 操作人快照（系统动作为空）
   * @param detail 明细（原始 JSON 字符串；页面只展示，不解析）
   * @param createdAt 发生时间
   */
  record AuditRow(
      UUID id,
      String action,
      String resourceType,
      String resourceId,
      String actorName,
      String detail,
      Instant createdAt) {}
}
