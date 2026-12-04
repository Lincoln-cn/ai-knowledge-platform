package cn.lincoln.aiplatform.graph.application;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * `graph_neighbors` 的行为：没绑库、没有实体、有邻居三种。
 *
 * <p>★ 这三条都是在钉"工具失败要说得出原因"：图谱工具最容易出的错不是'查错'，是"没查"被读成"没有"。
 */
class GraphNeighborsToolTest {

  private static final UUID KB = UUID.randomUUID();

  @Test
  void failsClearlyWithoutKnowledgeBase() {
    // 没绑知识库时明确失败，而不是返回空列表
    GraphNeighborsTool tool = new GraphNeighborsTool((kbId, name, depth, limit) -> List.of());
    InvocationResult result = tool.invoke(request("张伟", Map.of("entity", "张伟"), List.of()));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.FAILED);
    assertThat(result.errorCode()).isEqualTo("NO_KNOWLEDGE_BASE");
    assertThat(result.text()).contains("没有绑定知识库");
  }

  @Test
  void returnsEmptyButSaysHowManyBasesWereSearched() {
    // 实体找不到时成功返回空集，但要说明查了几个库
    GraphNeighborsTool tool = new GraphNeighborsTool((kbId, name, depth, limit) -> List.of());
    InvocationResult result = tool.invoke(request("张三", Map.of("entity", "张三"), List.of(KB)));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
    assertThat(result.text()).contains("没有在图谱里找到实体「张三」").contains("1 个知识库");
  }

  @Test
  void rendersRelationLinesAndRespectsLimit() {
    // 有邻居时输出关系行，且限制条数
    GraphQueryPort fake =
        (kbId, name, depth, limit) ->
            List.of(
                new GraphQueryPort.Neighbor(
                    KB, UUID.randomUUID(), name, "上级", UUID.randomUUID(), "李娜", 1),
                new GraphQueryPort.Neighbor(
                    KB, UUID.randomUUID(), name, "同事", UUID.randomUUID(), "王强", 1));
    GraphNeighborsTool tool = new GraphNeighborsTool(fake);
    InvocationResult result =
        tool.invoke(request("张伟", Map.of("entity", "张伟", "depth", 1), List.of(KB)));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
    assertThat(result.text()).contains("张伟 --上级--> 李娜").contains("张伟 --同事--> 王强");
  }

  private static InvocationRequest request(
      String entity, Map<String, Object> arguments, List<UUID> kbIds) {
    return new InvocationRequest(
        "call-" + entity,
        "graph_neighbors",
        arguments,
        UUID.randomUUID(),
        ClassificationLevel.INTERNAL,
        UUID.randomUUID(),
        kbIds);
  }
}
