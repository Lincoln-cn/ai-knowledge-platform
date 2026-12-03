package cn.lincoln.aiplatform.graph.application;

import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 图谱多跳工具（{@code 0.13.x} · #393）：查一个实体在知识库图谱里的邻居。
 *
 * <p>★ 知识库从哪来：<strong>这一轮对话绑定的库</strong>（{@code InvocationRequest.kbIds()}，由 {@code ChatService} 从
 * {@code turn.kbIds()} 填入）。为什么不按 {@code ScopeFilter} 扫"用户可见的所有库"：那样跨库同名实体会被合在一起，
 * 工具回答"张伟认识李娜"时说不清是哪个张伟。
 *
 * <p>★ 没绑库时<strong>明确失败</strong>而不是返回空列表：空列表会被模型读成"图谱里没有这个实体"，
 * 而真实原因是"这一轮根本没开图谱的检索范围"。两者对用户的下一步动作完全不同。
 */
@Component
public class GraphNeighborsTool implements ToolExecutor {

  public static final String NAME = "graph_neighbors";

  private static final int MAX_RESULT_LINES = 20;

  private final GraphQueryPort query;

  public GraphNeighborsTool(GraphQueryPort query) {
    this.query = query;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public ToolSpec spec() {
    return new ToolSpec(
        NAME,
        "查一个实体在知识库图谱里的邻居（关系类型 + 邻居名）。用于回答「谁和谁有关系」「某人的上级/下属是谁」这类问题。"
            + "只在当前对话绑定了知识库时可用；实体名要精确（例如「张伟」而不是「张」）。",
        new java.util.LinkedHashMap<>(
            java.util.Map.of(
                "type",
                "object",
                "properties",
                java.util.Map.of(
                    "entity",
                    java.util.Map.of("type", "string", "description", "实体名（精确匹配）"),
                    "depth",
                    java.util.Map.of(
                        "type",
                        "integer",
                        "description",
                        "跳数：1 = 直接相连，2 = 两跳内",
                        "minimum",
                        1,
                        "maximum",
                        2)),
                "required",
                List.of("entity"))));
  }

  @Override
  public InvocationResult invoke(InvocationRequest request) {
    long startedAt = System.nanoTime();
    List<UUID> kbIds = request.kbIds() == null ? List.of() : request.kbIds();
    if (kbIds.isEmpty()) {
      return InvocationResult.failed(
          InvocationResult.Status.FAILED,
          "这一轮没有绑定知识库，图谱工具不可用（先给应用或提示词绑定知识库）。",
          "NO_KNOWLEDGE_BASE",
          elapsedMs(startedAt));
    }
    Object rawEntity = request.arguments().get("entity");
    String entity = rawEntity == null ? "" : String.valueOf(rawEntity).trim();
    if (entity.isEmpty()) {
      return InvocationResult.failed(
          InvocationResult.Status.FAILED,
          "缺少 entity 参数：要查的实体名是什么？",
          "INVALID_ARGUMENT",
          elapsedMs(startedAt));
    }
    int depth = depthOf(request.arguments().get("depth"));

    List<GraphQueryPort.Neighbor> hits = new ArrayList<>();
    for (UUID kbId : kbIds) {
      hits.addAll(query.neighbors(kbId, entity, depth, MAX_RESULT_LINES - hits.size()));
      if (hits.size() >= MAX_RESULT_LINES) {
        break;
      }
    }

    if (hits.isEmpty()) {
      return InvocationResult.succeeded(
          "没有在图谱里找到实体「" + entity + "」的邻居（已查 " + kbIds.size() + " 个知识库，depth=" + depth + "）。",
          elapsedMs(startedAt));
    }

    Set<String> lines = new LinkedHashSet<>();
    for (GraphQueryPort.Neighbor hit : hits) {
      lines.add(
          "- "
              + hit.entityName()
              + " --"
              + hit.relation()
              + "--> "
              + hit.neighborName()
              + "（"
              + hit.depth()
              + " 跳）");
    }
    String text =
        "实体「"
            + entity
            + "」的邻居（depth="
            + depth
            + "，共 "
            + hits.size()
            + " 条）：\n"
            + lines.stream().limit(MAX_RESULT_LINES).collect(Collectors.joining("\n"));
    return InvocationResult.succeeded(text, elapsedMs(startedAt));
  }

  private static int depthOf(Object raw) {
    if (raw instanceof Number number) {
      return Math.max(1, Math.min(2, number.intValue()));
    }
    if (raw instanceof String text) {
      try {
        return Math.max(1, Math.min(2, Integer.parseInt(text.trim())));
      } catch (NumberFormatException ignored) {
        return 1;
      }
    }
    return 1;
  }

  @Override
  public void cancel(String invocationId) {
    // 只读查询，没有可取消的进程
  }

  private static long elapsedMs(long startedAt) {
    return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000L);
  }
}
