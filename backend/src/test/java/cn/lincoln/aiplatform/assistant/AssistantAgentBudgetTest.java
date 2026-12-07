package cn.lincoln.aiplatform.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.assistant.domain.Assistant;
import cn.lincoln.aiplatform.assistant.domain.AssistantType;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 应用级任务预算（0.14.0 A3）的领域读数。
 *
 * <p>三条判据：① 只有 AGENT 能配；② 每一格都有上下界，非法值不能落库；③ 传 null 等于"跟随部署"，必须能把已有覆盖清掉 —— 否则界面上关了开关，库里仍是旧值。
 */
class AssistantAgentBudgetTest {

  private static final UUID OWNER = UUID.fromString("00000000-0000-4000-8000-000000000001");

  @Test
  void agentAcceptsBudgetWithinBounds() {
    Assistant agent = assistant(AssistantType.AGENT);

    agent.applyAgentBudget(12, 6, 10, 120, OWNER);

    assertThat(agent.agentMaxSteps()).isEqualTo(12);
    assertThat(agent.agentMaxToolRounds()).isEqualTo(6);
    assertThat(agent.agentMaxCallsPerRound()).isEqualTo(10);
    assertThat(agent.agentMaxTotalSeconds()).isEqualTo(120);
  }

  @Test
  void simpleRejectsBudget() {
    Assistant simple = assistant(AssistantType.SIMPLE);

    assertThatThrownBy(() -> simple.applyAgentBudget(8, null, null, null, OWNER))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("只有 AGENT");
  }

  @Test
  void nullClearsExistingBudget() {
    Assistant agent = assistant(AssistantType.AGENT);
    agent.applyAgentBudget(8, 4, 5, 300, OWNER);

    agent.applyAgentBudget(null, null, null, null, OWNER);

    assertThat(agent.agentMaxSteps()).isNull();
    assertThat(agent.agentMaxToolRounds()).isNull();
    assertThat(agent.agentMaxCallsPerRound()).isNull();
    assertThat(agent.agentMaxTotalSeconds()).isNull();
  }

  @Test
  void outOfRangeIsRejected() {
    Assistant agent = assistant(AssistantType.AGENT);

    assertThatThrownBy(() -> agent.applyAgentBudget(0, 4, 5, 300, OWNER))
        .hasMessageContaining("最大步数");
    assertThatThrownBy(() -> agent.applyAgentBudget(8, 17, 5, 300, OWNER))
        .hasMessageContaining("工具往返轮数");
    assertThatThrownBy(() -> agent.applyAgentBudget(8, 4, 33, 300, OWNER))
        .hasMessageContaining("单轮工具调用数");
    assertThatThrownBy(() -> agent.applyAgentBudget(8, 4, 5, 29, OWNER))
        .hasMessageContaining("任务总时长");
    assertThatThrownBy(() -> agent.applyAgentBudget(8, 4, 5, 3601, OWNER))
        .hasMessageContaining("任务总时长");
  }

  private static Assistant assistant(AssistantType type) {
    return new Assistant(
        UUID.randomUUID(),
        "预算读数",
        "🤖",
        "",
        type,
        UUID.fromString("00000000-0000-4000-8000-000000000002"),
        "你是助手",
        OWNER,
        OWNER);
  }
}
