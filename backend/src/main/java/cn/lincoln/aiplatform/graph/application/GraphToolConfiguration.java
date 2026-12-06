package cn.lincoln.aiplatform.graph.application;

import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 图谱工具的装配：0.15.0 起走 {@code @Tool} 适配器，不再直接暴露手写执行器。 */
@Configuration
public class GraphToolConfiguration {

  @Bean
  ToolExecutor graphNeighborsExecutor(GraphQueryPort query) {
    return SpringAiToolAdapter.adapt(
        () -> new GraphNeighborsFunction(query), GraphNeighborsTool.NAME);
  }
}
