package cn.lincoln.aiplatform.platform.graph;

import java.util.List;
import java.util.UUID;

/**
 * 图谱索引端口：knowledge 在分段落库之后通知"这一段可以抽实体与关系了"。
 *
 * <p>★ 为什么必须走端口而不是直接调 graph 的服务：知识库入库和"图谱怎么建"是两个域，knowledge 不该知道 图谱用 NER 还是规则、用不用 LLM 补抽。2026-12-03
 * 图谱独立成 {@code graph} 模块时把这条依赖钉在 platform 上（{@code ModuleBoundaryTest} 断言 knowledge 不依赖 graph）。
 *
 * <p>★ 失败语义：实现方内部自己 try/catch（抽取失败不影响文档可用性），本端口不声明任何受检异常。
 */
public interface GraphIndexPort {

  /** 一个待抽取的分段：{@code id} 用于把「实体出现在哪一段」记下来，扩召回要靠它。 */
  record Segment(UUID id, String content) {}

  /**
   * 把一批分段交给图谱侧抽取。
   *
   * @param kbId 知识库；图谱按库隔离
   * @param documentId 文档
   * @param segments 分段（文档顺序）
   */
  void extract(UUID kbId, UUID documentId, List<Segment> segments);
}
