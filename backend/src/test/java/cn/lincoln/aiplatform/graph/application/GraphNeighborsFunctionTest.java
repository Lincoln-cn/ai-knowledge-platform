package cn.lincoln.aiplatform.graph.application;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class GraphNeighborsFunctionTest {

  @Test
  void adapterReadsKnowledgeBaseFromInvocationContext() {
    GraphQueryPort query =
        (kbId, entity, depth, limit) ->
            List.of(
                new GraphQueryPort.Neighbor(
                    kbId, UUID.randomUUID(), entity, "汇报给", UUID.randomUUID(), "李娜", depth));
    ToolExecutor executor =
        SpringAiToolAdapter.adapt(() -> new GraphNeighborsFunction(query), GraphNeighborsTool.NAME);

    UUID kbId = UUID.randomUUID();
    InvocationResult result =
        executor.invoke(
            new InvocationRequest(
                "inv-graph",
                GraphNeighborsTool.NAME,
                Map.of("entity", "张伟", "depth", 1),
                UUID.randomUUID(),
                ClassificationLevel.INTERNAL,
                UUID.randomUUID(),
                List.of(kbId)));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
    assertThat(result.text()).contains("张伟", "李娜", "汇报给");
  }
}
