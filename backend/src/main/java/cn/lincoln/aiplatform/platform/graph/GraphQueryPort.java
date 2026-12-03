package cn.lincoln.aiplatform.platform.graph;

import java.util.List;
import java.util.UUID;

/**
 * 图谱查询端口（平台层接口，实现在 {@code graph} 模块）。
 *
 * <p>为什么放在 {@code platform} 而不是直接让调用方依赖 {@code graph}：消费方有两类 —— 检索扩召回（{@code retrieval}） 与 Agent
 * 的图谱工具（{@code graph} 自己实现、{@code toolkit} 只认端口）。让它们看见 {@code graph} 的内部类，
 * 等于把"图谱内部怎么存"泄露给两个模块；端口的形状（实体名 + 关系 + 邻居名 + 深度）是它们真正需要的全部。
 *
 * <p>★ 查询按 <strong>知识库</strong> 分：同名的"张伟"在两个库里是两个实体，跨库合并会让工具回答"张伟认识李娜" 却说不清是哪个张伟。
 */
public interface GraphQueryPort {

  /**
   * 查实体在指定知识库里的邻居（{@code depth} 跳内，含关系方向）。
   *
   * @param kbId 知识库
   * @param entityName 实体名（精确匹配；解析不到就是空列表，不做模糊猜）
   * @param depth 跳数（1–2；>2 直接按 2 处理，避免一条链把整个图拉出来）
   * @param limit 结果上限
   * @return 邻居列表（按深度、名字排序）
   */
  List<Neighbor> neighbors(UUID kbId, String entityName, int depth, int limit);

  /**
   * 一条邻居。
   *
   * @param kbId 知识库
   * @param entityId 起点实体
   * @param entityName 起点实体名
   * @param relation 关系类型（{@code gr_relation.type}）
   * @param neighborId 邻居实体
   * @param neighborName 邻居实体名
   * @param depth 距离起点的跳数（1 = 直接相连）
   */
  record Neighbor(
      UUID kbId,
      UUID entityId,
      String entityName,
      String relation,
      UUID neighborId,
      String neighborName,
      int depth) {}
}
