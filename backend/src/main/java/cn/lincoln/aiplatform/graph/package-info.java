/**
 * 图谱模块：实体、关系、词典、抽取、质量与展示。
 *
 * <p>2026-12-03 从 {@code knowledge} 抽出（用户拍板：图谱独立成模块、连表一起搬）。搬出来的判据： 这一域有自己的 生命周期（抽取、合并、质量巡检、图谱查询），且被
 * {@code retrieval}（扩召回）与 Agent（多跳工具） 共用 —— 留在 knowledge 里会让"谁的代码"一直含糊。
 *
 * <p>与 {@code knowledge} 的关系是<strong>单向</strong>：knowledge 通过 {@code platform} 里的 {@link
 * cn.lincoln.aiplatform.platform.graph.GraphIndexPort} 在入库后触发抽取，<strong>不直接 import 本模块</strong> ——
 * 这条靠 {@code ModuleBoundaryTest} 钉住。
 *
 * <p>依赖 {@code modelcatalog} 只为"LLM 补抽关系"那一条开关（{@code app.graph.llm-relations.enabled}，
 * 默认关）；关着时这条路径不会被走到。
 *
 * <p>★ 仍允许依赖 {@code knowledge} 的 {@code DocumentRepository}/{@code SegmentRepository}：
 * 抽取要按文档/分段读原文。这两个仓库的只读查询下一步会收进 {@code platform} 的端口，收完之后本行即可删除 —— 现在先显式承认方向，而不是靠路径巧合。
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "graph",
    allowedDependencies = {
      "platform",
      "modelcatalog",
      "knowledge::documents",
      "toolkit",
      "toolkit::springai"
    })
package cn.lincoln.aiplatform.graph;
