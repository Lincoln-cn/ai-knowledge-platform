package cn.lincoln.aiplatform.graph.application;

import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 图谱多跳工具的 {@code @Tool} 外壳（0.15.0 · A5）。
 *
 * <p>★ 为什么还要委托给 {@link GraphNeighborsTool}：真正的查询、空库失败、深度夹取都在那里， 这里只做两件事 —— 把模型给的两个参数拼回 {@link
 * InvocationRequest}，以及把非成功结果翻译成异常（适配器会把它变成 FAILED， 模型能看到同一条文案）。行为与旧执行器一致。
 */
public class GraphNeighborsFunction {

  private final GraphNeighborsTool delegate;

  public GraphNeighborsFunction(GraphQueryPort query) {
    this.delegate = new GraphNeighborsTool(query);
  }

  @Tool(
      name = GraphNeighborsTool.NAME,
      description =
          "查一个实体在知识库图谱里的邻居（关系类型 + 邻居名）。用于回答「谁和谁有关系」「某人的上级/下属是谁」这类问题。"
              + "只在当前对话绑定了知识库时可用；实体名要精确（例如「张伟」而不是「张」）。")
  public String graphNeighbors(
      @ToolParam(description = "实体名（精确匹配）") String entity,
      @ToolParam(description = "跳数：1 = 直接相连，2 = 两跳内", required = false) Integer depth,
      ToolContext context) {
    InvocationRequest original = (InvocationRequest) context.getContext().get("aip.invocation");
    if (original == null) {
      throw new IllegalStateException("缺少调用上下文：图谱工具只能由平台工具链路调用");
    }
    Map<String, Object> arguments = new LinkedHashMap<>();
    if (entity != null) {
      arguments.put("entity", entity);
    }
    if (depth != null) {
      arguments.put("depth", depth);
    }
    InvocationResult result =
        delegate.invoke(
            new InvocationRequest(
                original.invocationId(),
                GraphNeighborsTool.NAME,
                arguments,
                original.subjectId(),
                original.clearance(),
                original.conversationId(),
                original.kbIds()));
    if (result.status() != InvocationResult.Status.SUCCEEDED) {
      throw new IllegalStateException(result.text());
    }
    return result.text();
  }
}
