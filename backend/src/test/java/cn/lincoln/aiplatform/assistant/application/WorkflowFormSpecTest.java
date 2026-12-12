package cn.lincoln.aiplatform.assistant.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkflowFormSpecTest {

  @Test
  void questionNodeGetsAQueryFieldAndItsPromptAsGuide() {
    WorkflowCompiler.PlanStep step =
        new WorkflowCompiler.PlanStep(
            "q1", "QUESTION_NODE", 0, null, Map.of("rewritePrompt", "请补充你的问题"));

    WorkflowFormSpec spec = WorkflowFormSpec.of(step);

    assertThat(spec.fields()).hasSize(1);
    assertThat(spec.fields().get(0).key()).isEqualTo("query");
    assertThat(spec.fields().get(0).required()).isTrue();
    assertThat(spec.fields().get(0).placeholder()).isEqualTo("请输入补充内容");
    assertThat(spec.contentType()).isEqualTo("请补充你的问题");
  }

  @Test
  void formNodeWithoutFieldsStaysAnEmptyTable() {
    WorkflowCompiler.PlanStep step =
        new WorkflowCompiler.PlanStep("f1", "FORM_NODE", 0, null, Map.of());

    WorkflowFormSpec spec = WorkflowFormSpec.of(step);

    assertThat(spec.fields()).isEmpty();
    assertThat(spec.contentType()).isEqualTo("table");
  }
}
