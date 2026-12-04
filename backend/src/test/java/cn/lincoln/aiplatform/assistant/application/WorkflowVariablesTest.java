package cn.lincoln.aiplatform.assistant.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** {@link WorkflowVariables} 的解析顺序与"未命中保留原样"。 */
class WorkflowVariablesTest {

  private static FlowState state() {
    FlowState state = new FlowState();
    state.write("query", "住宿标准", KeyUpdate.REPLACE);
    state.write("form_data", "{\"name\":\"张三\",\"days\":3}", KeyUpdate.REPLACE);
    state.write("form_data_name", "张三", KeyUpdate.REPLACE);
    state.write("price", "$5 \\ 折扣", KeyUpdate.REPLACE);
    return state;
  }

  @Test
  void rendersAFlatKey() {
    assertThat(WorkflowVariables.render("问题：${query}", state())).isEqualTo("问题：住宿标准");
  }

  @Test
  void rendersADottedKeyThroughTheFlatFieldWrittenOnResume() {
    assertThat(WorkflowVariables.render("${form_data.name} 请 ${form_data.days} 天", state()))
        .as("续跑时写的是平铺键 form_data_name，点号形式必须先命中它")
        .isEqualTo("张三 请 3 天");
  }

  @Test
  void rendersADottedKeyThroughTheJsonWhenNoFlatFieldExists() {
    FlowState state = new FlowState();
    state.write("form_data", "{\"name\":\"李四\"}", KeyUpdate.REPLACE);

    assertThat(WorkflowVariables.render("${form_data.name}", state)).isEqualTo("李四");
  }

  @Test
  void keepsAnUnknownPlaceholderAsIs() {
    assertThat(WorkflowVariables.render("${nope} 与 ${form_data.missing}", state()))
        .as("未命中保留原样：替换成空串会把「配错了」与「值确实是空」混成一个读数")
        .isEqualTo("${nope} 与 ${form_data.missing}");
  }

  @Test
  void doesNotBlowUpOnDollarAndBackslashInValues() {
    assertThat(WorkflowVariables.render("${price}", state())).isEqualTo("$5 \\ 折扣");
  }

  @Test
  void leavesPlainTextAlone() {
    assertThat(WorkflowVariables.render("没有占位符的一段话", state())).isEqualTo("没有占位符的一段话");
  }
}
