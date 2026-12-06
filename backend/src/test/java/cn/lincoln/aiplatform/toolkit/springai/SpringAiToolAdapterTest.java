package cn.lincoln.aiplatform.toolkit.springai;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

class SpringAiToolAdapterTest {

  @Test
  void adaptsAnnotatedToolAndParsesSchema() {
    List<ToolExecutor> executors = SpringAiToolAdapter.adaptAll(Calculator::new);
    assertThat(executors).extracting(ToolExecutor::name).containsExactly("sum");
    ToolExecutor sum = executors.getFirst();
    assertThat(sum.spec().parameters()).containsEntry("type", "object");
    assertThat(sum.spec().parameters().toString()).contains("a", "b");

    InvocationResult result =
        sum.invoke(
            new InvocationRequest(
                "inv-1",
                "sum",
                Map.of("a", 2, "b", 3),
                UUID.randomUUID(),
                ClassificationLevel.INTERNAL,
                UUID.randomUUID()));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
    assertThat(result.text()).isEqualTo("5");
    assertThat(result.artifacts()).isEmpty();
  }

  @Test
  void migratedEchoKeepsItsNameAndBehavior() {
    ToolExecutor echo =
        SpringAiToolAdapter.adapt(
            cn.lincoln.aiplatform.toolkit.springai.builtin.EchoTool::new, "echo");

    InvocationResult result =
        echo.invoke(
            new InvocationRequest(
                "inv-echo",
                "echo",
                Map.of("text", "hello"),
                UUID.randomUUID(),
                ClassificationLevel.INTERNAL,
                UUID.randomUUID()));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
    assertThat(result.text()).isEqualTo("hello");
  }

  static class Calculator {

    @Tool(name = "sum", description = "把两个整数相加")
    int sum(@ToolParam(description = "第一个加数") int a, @ToolParam(description = "第二个加数") int b) {
      return a + b;
    }
  }
}
