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
      UUID taskId,
      String status,
      String resultText,
      String errorCode,
      int stepCount,
      int toolCalls,
      String plan,
      int promptTokens,
      int completionTokens);

  /**
   * 可续跑任务的读数（{@code 0.11.0 · A6}）。
   *
   * <p>★ 只取续跑需要的东西：{@code plan} 是上一轮形成的计划（续跑不重新规划），{@code stepCount} 是已经走完的步数 （续跑从它后面开始计数）。{@code
   * status} 一起带出来，是为了在服务层判断"这个任务现在能不能续"—— 只有 {@code PAUSED} 能续。
   */
  record Resumable(
      UUID taskId,
      UUID conversationId,
      String goal,
      String plan,
      int stepCount,
      int toolCalls,
      String status) {}

  /**
   * 本会话最近一条 {@code PAUSED} 任务（0.12 · C 的「跨轮目标」）。
   *
   * <p>★ 只按会话判定：会话本身就是话题边界 —— 用户换话题会新建会话，所以"同一会话里还有没走完的 任务"是"接着上一轮"的可靠信号。显式传入的 {@code
   * resumeTaskId}（用户点了「继续」）优先于它。
   *
   * <p>查不到返回 {@link java.util.Optional#empty()}（不是抛错）：没有可续的任务是正常状态。
   */
  java.util.Optional<UUID> latestPaused(UUID conversationId);

  /**
   * 读回一个任务（续跑用）。
   *
   * <p>★ 必须带 {@code conversationId}：任务主键是全局唯一的，但"能续哪个任务"应当由会话归属决定 —— 只按 taskId 查会让知道 id
   * 的人读到别人的计划。查不到返回 {@code null}（调用方按"没有可续跑的任务"处理）。
   */
  Resumable load(UUID taskId, UUID conversationId);

  /**
   * 同一会话里已经写出的产物文件名（只取名字，不带字节；0.12 · 跨任务复用）。
   *
   * <p>★ 用途只有一个：新任务开始时告诉计划"上一轮已经产出了哪些文件"，让它优先复用而不是重写。 不返回内容 —— 内容可能很大，且计划模型不需要它。
   *
   * <p>读不到返回空列表（运行读数，不拖死问答）。
   */
  java.util.List<String> previousArtifactNames(UUID conversationId, int limit);

  /**
   * 按用户显式选择的产物 id 读回文件名（{@code 0.14.0 · B2}）。
   *
   * <p>★ 这是「显式挂载」的服务端一半：只认属于本会话的产物，并按调用方给的顺序返回 —— 顺序就是用户 在清单里勾选的顺序，计划模型看到的名字顺序应当与界面一致。不属于本会话的 id
   * 直接丢弃， 由调用方判断"是不是全都没了"。
   *
   * <p>读不到返回空列表（运行读数，不拖死问答）。
   */
  java.util.List<String> resolveArtifactNames(
      UUID conversationId, java.util.List<UUID> artifactIds);

  /**
   * 把 {@code PAUSED} 的任务改回 {@code RUNNING}（{@code resume_count + 1}）。
   *
   * <p>★ 只对 {@code PAUSED} 生效：对已经 {@code SUCCEEDED}/{@code FAILED} 的任务"续跑"没有意义， 也不该把它改回
   * RUNNING（那会让一张终态记录重新变成"进行中"）。更新 0 行 = 状态不合适，由调用方先 {@link #load} 判断。
   */
  void resume(UUID taskId);
}
