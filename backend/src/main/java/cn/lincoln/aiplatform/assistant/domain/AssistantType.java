package cn.lincoln.aiplatform.assistant.domain;

/**
 * 应用类型（契约 {@code AssistantType}）—— ★ <strong>创建时选定，之后不可更改</strong>（SRS 02 / FR-04）。
 *
 * <p>为什么不可改：改成编排或反之不是"改一个字段"，而是把一个应用换成另一个应用 —— 配置体不同（简单应用在本模块、 编排应用在 {@code workflow}
 * 模块）、可用性判定不同、导出包里带不带流程定义也不同。 允许改会留下一批"类型是 A 而配置体是 B"的存量数据，且<strong>没有任何地方会报错</strong>。
 *
 * <p>取值是 SCREAMING_SNAKE_CASE（{@code 14 §2.1}），与库里 {@code chk_as_type} 的 check 逐字一致。
 */
public enum AssistantType {

  /** 简单应用：角色提示词 + 知识库 + 检索参数。★ 必须有对话模型。 */
  SIMPLE,

  /**
   * 智能体应用：一个目标、多步推进（0.11.0）。
   *
   * <p>★ 与 {@link #SIMPLE} 的差别不在"能不能调工具"（SIMPLE 在 0.10.x 已经能调），而在<strong>执行形状</strong>： SIMPLE
   * 是"问一句、最多往返几次工具、给一个答案"；AGENT 是"给一个目标、模型自己拆步骤、循环推进到收敛"， 且有一个任务级的工作区（产物可跨步骤复用）。
   *
   * <p>★ 必须有对话模型（与 SIMPLE 同一条规则）—— 没有模型的智能体无法规划，等于一个空应用。
   */
  AGENT,

  /** 编排应用：画布式流程。★ 没有"应用级模型" —— 模型在各节点里，可以一个流程用多个模型。 */
  WORKFLOW
}
